"""Build the first BranchBraid code map from a local Git commit."""

from __future__ import annotations

import argparse
import ast
from collections import Counter, defaultdict
from dataclasses import asdict, dataclass
from importlib.metadata import version
import json
import os
from pathlib import Path, PurePosixPath
import re
import subprocess
import sys
import tempfile

try:
    import tomllib
except ModuleNotFoundError:  # Python 3.10
    import tomli as tomllib


# Java invokes the trusted worker by absolute path in Python isolated mode.
if __package__:
    from .languages import analyze_source, detect_language, js_import_candidates
else:
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    from languages import analyze_source, detect_language, js_import_candidates

PIPELINE = "polyglot-v4"


MAX_TREE_BYTES = 16 * 1024 * 1024
MAX_BLOB_BYTES = 256 * 1024
MAX_SOURCE_BYTES = 16 * 1024 * 1024
MAX_SOURCE_FILES = 2_000
MAX_EXCERPT_FILE_BYTES = 8 * 1024
MAX_EXCERPT_TOTAL_BYTES = 1024 * 1024
GIT_TIMEOUT = 30
EXCLUDED_DIRECTORIES = {".venv", "__pycache__", "build", "dist", "node_modules", "vendor"}
SENSITIVE_NAMES = {"credentials", "credentials.json", "id_ed25519", "id_rsa", "secrets.json"}
SENSITIVE_SUFFIXES = {".pem", ".key", ".p12", ".pfx", ".jks", ".keystore"}
COMMIT_ID = re.compile(r"(?:[a-fA-F0-9]{40}|[a-fA-F0-9]{64})")


@dataclass(frozen=True)
class GitFile:
    path: str
    blob: str
    size: int


@dataclass(frozen=True)
class Span:
    start_byte: int
    end_byte: int
    start_line: int
    end_line: int


@dataclass(frozen=True)
class Symbol:
    qualified_name: str
    kind: str
    span: Span


@dataclass(frozen=True)
class Import:
    name: str
    relative_level: int
    span: Span


def git(repo: Path, *args: str, data: bytes = b"", output_limit: int = 1024) -> bytes:
    command = ["git", "--no-replace-objects", "-C", str(repo), *args]
    env = {**os.environ, "GIT_NO_LAZY_FETCH": "1", "GIT_ALLOW_PROTOCOL": ""}
    with tempfile.TemporaryFile() as output:
        subprocess.run(
            command, input=data, stdout=output, stderr=subprocess.PIPE,
            env=env, check=True, timeout=GIT_TIMEOUT,
        )
        output.seek(0)
        result = output.read(output_limit + 1)
    if len(result) > output_limit:
        raise ValueError(f"Git {args[0]} output exceeds the indexing limit.")
    return result


def manifest(tree: bytes) -> tuple[list[GitFile], Counter[str]]:
    files: list[GitFile] = []
    skipped: Counter[str] = Counter()
    total_bytes = 0
    for entry in tree.split(b"\0"):
        if not entry:
            continue
        metadata, path_bytes = entry.split(b"\t", 1)
        mode, _, oid, size_text = metadata.split()
        try:
            path = PurePosixPath(path_bytes.decode("utf-8"))
        except UnicodeDecodeError:
            skipped["path_encoding"] += 1
            continue
        if mode not in {b"100644", b"100755"}:
            skipped["non_regular"] += 1
        elif any(part in EXCLUDED_DIRECTORIES or part.startswith(".") for part in path.parts[:-1]):
            skipped["excluded_directory"] += 1
        elif (path.name.lower() in SENSITIVE_NAMES or path.name.startswith(".env")
              or path.suffix.lower() in SENSITIVE_SUFFIXES):
            skipped["sensitive_path"] += 1
        else:
            size = int(size_text)
            if size > MAX_BLOB_BYTES:
                skipped["blob_size"] += 1
                continue
            if len(files) == MAX_SOURCE_FILES or total_bytes + size > MAX_SOURCE_BYTES:
                raise ValueError("The snapshot exceeds the supported file count or source size.")
            files.append(GitFile(path.as_posix(), oid.decode("ascii"), size))
            total_bytes += size
    return files, skipped


def read_blobs(repo: Path, files: list[GitFile]) -> dict[str, bytes]:
    unique = {file.blob: file.size for file in files}
    if not unique:
        return {}

    request = "".join(f"{oid}\n" for oid in unique).encode("ascii")
    output = git(repo, "cat-file", "--batch", data=request,
                 output_limit=sum(unique.values()) + 100 * len(unique))
    position = 0
    blobs = {}
    for oid, size in unique.items():
        end = output.find(b"\n", position)
        expected = f"{oid} blob {size}".encode("ascii")
        if end < 0 or output[position:end] != expected:
            raise ValueError(f"Git could not read blob {oid}.")
        start = end + 1
        position = start + size
        if output[position:position + 1] != b"\n":
            raise ValueError(f"Git returned a truncated blob {oid}.")
        blobs[oid] = output[start:position]
        position += 1
    return blobs


def python_source_roots(files: list[GitFile], blobs: dict[str, bytes]) -> list[PurePosixPath]:
    """Read declared setuptools import roots from the pinned project metadata."""
    config = next((blobs[file.blob] for file in files if file.path == "pyproject.toml"), None)
    if config is None:
        return []
    try:
        table = tomllib.loads(config.decode("utf-8-sig")).get("tool", {}).get("setuptools", {})
        package_dir = table.get("package-dir", {}).get("")
        packages = table.get("packages", {})
        where = packages.get("find", {}).get("where", []) if isinstance(packages, dict) else []
    except (UnicodeDecodeError, ValueError, AttributeError, RecursionError):
        return []
    entries = [package_dir, *(where if isinstance(where, list) else [])]
    roots = {PurePosixPath(value) for value in entries if isinstance(value, str) and value}
    return sorted((path for path in roots if path.parts and not path.is_absolute() and ".." not in path.parts),
                  key=lambda path: (-len(path.parts), str(path)))


def module_name(path: str, roots: list[PurePosixPath]) -> str:
    location = PurePosixPath(path)
    for root in roots:
        if root in location.parents:
            location = location.relative_to(root)
            break
    parts = location.with_suffix("").parts
    if parts[-1] == "__init__":
        parts = parts[:-1]
    return ".".join(parts) if all(part.isidentifier() for part in parts) else ""


def parse_python(data: bytes, module: str) -> tuple[str, list[Symbol], list[Import]]:
    if data.startswith(b"version https://git-lfs.github.com/spec/v1\n"):
        return "lfs_pointer", [], []
    if b"\0" in data:
        return "binary", [], []
    try:
        tree = ast.parse(data.decode("utf-8-sig"))
    except UnicodeDecodeError:
        return "unsupported_encoding", [], []
    except (SyntaxError, RecursionError):
        return "syntax_error", [], []

    line_starts = [3 if data.startswith(b"\xef\xbb\xbf") else 0]
    line_starts.extend(match.end() for match in re.finditer(rb"\r\n|\n|\r", data))

    def span(node: ast.stmt) -> Span:
        assert node.end_lineno is not None and node.end_col_offset is not None
        return Span(
            line_starts[node.lineno - 1] + node.col_offset,
            line_starts[node.end_lineno - 1] + node.end_col_offset,
            node.lineno,
            node.end_lineno,
        )

    symbols = []
    imports = []
    stack = [(tree, module)]
    while stack:
        node, scope = stack.pop()
        if isinstance(node, (ast.ClassDef, ast.FunctionDef, ast.AsyncFunctionDef)):
            scope = f"{scope}.{node.name}" if scope else node.name
            kind = "class" if isinstance(node, ast.ClassDef) else "function"
            symbols.append(Symbol(scope, kind, span(node)))
        elif isinstance(node, ast.Import):
            imports.extend(Import(alias.name, 0, span(node)) for alias in node.names)
        elif isinstance(node, ast.ImportFrom):
            if node.module or any(alias.name == "*" for alias in node.names):
                imports.append(Import(node.module or "", node.level, span(node)))
            else:
                imports.extend(Import(alias.name, node.level, span(node)) for alias in node.names)
        stack.extend((child, scope) for child in reversed(list(ast.iter_child_nodes(node))))
    return "parsed", symbols, imports


def imported_module(file: GitFile, module: str, item: Import) -> str:
    if item.relative_level == 0:
        return item.name

    if not module:
        return ""
    package = module.split(".")
    if PurePosixPath(file.path).name != "__init__.py":
        package = package[:-1]
    if item.relative_level > len(package):
        return ""
    prefix = package[:len(package) - item.relative_level + 1]
    return ".".join([*prefix, item.name] if item.name else prefix)


def parser_profile() -> dict:
    return {"revision": 1, "python": list(sys.version_info[:3]), "grammars": version("tree-sitter-language-pack"),
            "tree_sitter": version("tree-sitter"), "pygments": version("pygments")}


def build_snapshot(repo: Path, commit: str, *, public_source: bool = False, previous: dict | None = None) -> dict:
    if not COMMIT_ID.fullmatch(commit):
        raise ValueError("Pass the full Git commit SHA.")
    commit = commit.lower()
    if git(repo, "cat-file", "-t", commit) != b"commit\n":
        raise ValueError("The supplied SHA must identify a commit.")

    files, skipped = manifest(git(repo, "ls-tree", "--full-tree", "-rlz", commit, output_limit=MAX_TREE_BYTES))
    blobs = read_blobs(repo, files)
    roots = python_source_roots(files, blobs)
    profile = parser_profile()
    cached_files = {}
    cached_imports = defaultdict(list)
    if (public_source and previous and previous.get("pipeline") == PIPELINE
            and previous.get("parser_profile") == profile):
        cached_files = {file["path"]: file for file in previous["files"]}
        # Link decisions belong to the previous tree; retain only raw import names and source spans.
        for collection in ("edges", "unresolved_imports"):
            for item in previous[collection]:
                cached_imports[item["source"]].append((item["import"], item["span"]))
    targets: defaultdict[str, list[str]] = defaultdict(list)
    python_imports = []
    js_imports = []
    java_imports = []
    java_types = defaultdict(list)
    records = []
    coverage: defaultdict[str, Counter[str]] = defaultdict(Counter)
    skipped_content: Counter[str] = Counter()
    excerpt_budget = MAX_EXCERPT_TOTAL_BYTES
    for file in files:
        data = blobs[file.blob]
        if data.startswith(b"version https://git-lfs.github.com/spec/v1\n"):
            skipped_content["lfs_pointer"] += 1
            continue
        if b"\0" in data:
            skipped_content["binary"] += 1
            continue
        try:
            data.decode("utf-8-sig")
        except UnicodeDecodeError:
            skipped_content["unsupported_encoding"] += 1
            continue

        suffix = PurePosixPath(file.path).suffix.lower()
        language = detect_language(file.path)
        is_python = language == "python" and suffix in {".py", ".pyw"}
        module = module_name(file.path, roots) if is_python else None
        package = ""
        cached = cached_files.get(file.path)
        if (cached and cached["blob"] == file.blob and cached["language"] == language
                and cached.get("python_module") == module):
            status, symbols, chunks = cached["parse_status"], cached["symbols"], cached["chunks"]
            package = cached.get("java_package", "")
            references = cached_imports[file.path]
            if is_python:
                imports = [Import(name.lstrip("."), len(name) - len(name.lstrip(".")), Span(**span))
                           for name, span in references]
            else:
                imports = references
        else:
            status, symbols, imports, chunks, package = analyze_source(data, language, suffix)
            if is_python:
                status, python_symbols, imports = parse_python(data, module)
                symbols = [asdict(symbol) for symbol in python_symbols]
        if is_python:
            if module:
                targets[module].append(file.path)
            python_imports.append((file, module, imports))
        elif language == "java":
            for symbol in symbols:
                if symbol["kind"] in {"class", "interface", "record", "enum"} and "." not in symbol["qualified_name"]:
                    qualified = ".".join(part for part in (package, symbol["qualified_name"]) if part)
                    java_types[qualified].append(file.path)
            java_imports.append((file, imports))
        elif imports:
            js_imports.append((file, imports))

        coverage[language]["files"] += 1
        if status in {"parsed", "partial"}:
            coverage[language]["parsed_files"] += 1
        record = {
            **asdict(file),
            "language": language,
            "parse_status": status,
            "symbols": symbols,
            "chunks": chunks,
        }
        if public_source:
            if language == "java":
                record["java_package"] = package
            if is_python:
                record["python_module"] = module
            size = min(len(data), MAX_EXCERPT_FILE_BYTES, excerpt_budget)
            # All bytes were already validated. Only a trailing partial UTF-8 code point can be omitted.
            record["source_excerpt"] = data[:size].decode("utf-8-sig", errors="ignore")
            record["source_excerpt_truncated"] = size < len(data)
            excerpt_budget -= size
        records.append(record)

    edges = []
    unresolved = []
    for file, module, imports in python_imports:
        for item in imports:
            name = imported_module(file, module, item)
            evidence = {"source": file.path, "import": "." * item.relative_level + item.name, "span": asdict(item.span)}
            add_import(edges, unresolved, evidence, targets.get(name, []), "python_import")

    js_paths = {record["path"] for record in records
                if record["language"] in {"javascript", "typescript", "tsx"}}
    for file, imports in js_imports:
        for name, span in imports:
            evidence = {"source": file.path, "import": name, "span": span}
            add_import(edges, unresolved, evidence, js_import_candidates(file.path, name, js_paths), "js_import")

    for file, imports in java_imports:
        for name, span in imports:
            owner = name.removeprefix("static ").rsplit(".", 1)[0] if name.startswith("static ") else name
            evidence = {"source": file.path, "import": name, "span": span}
            add_import(edges, unresolved, evidence, java_types.get(owner, []), "java_import")

    # Match the order of a clean build even when a formerly unresolved import becomes local.
    for collection in (edges, unresolved):
        collection.sort(key=lambda item: (item["source"], item["span"]["start_byte"], item["import"]))

    return {
        "parser_profile": profile,
        "commit": commit,
        "pipeline": PIPELINE,
        "counts": {
            "tracked_entries": len(files) + sum(skipped.values()),
            "selected_files": len(files),
            "indexed_files": len(records),
            "parsed_files": sum(item["parsed_files"] for item in coverage.values()),
            "symbols": sum(len(record["symbols"]) for record in records),
            "resolved_imports": len(edges),
            "unresolved_imports": len(unresolved),
        },
        "languages": {name: {"files": counts["files"], "parsed_files": counts["parsed_files"]}
                      for name, counts in sorted(coverage.items())},
        "skipped": dict(skipped + skipped_content),
        "files": records,
        "edges": edges,
        "unresolved_imports": unresolved,
    }


def add_import(edges, unresolved, evidence, candidates, kind):
    if len(candidates) == 1 and candidates[0] != evidence["source"]:
        edges.append({**evidence, "target": candidates[0], "kind": kind})
    else:
        reason = "ambiguous" if len(candidates) > 1 else "self_reference" if candidates else "no_local_module"
        unresolved.append({**evidence, "reason": reason})


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", type=Path, required=True, help="Local Git repository")
    parser.add_argument("--commit", required=True, help="Full commit SHA to index")
    parser.add_argument("--output", type=Path, required=True, help="Destination for the JSON snapshot")
    parser.add_argument("--public-source", action="store_true", help="Include bounded excerpts for public repositories")
    parser.add_argument("--previous", type=Path, help="Trusted previously published public snapshot")
    args = parser.parse_args()
    temporary_path = None
    try:
        previous = None
        if args.public_source and args.previous:
            with args.previous.open(encoding="utf-8") as source:
                previous = json.load(source)
        snapshot = build_snapshot(args.repo, args.commit, public_source=args.public_source, previous=previous)
        with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", dir=args.output.parent, delete=False) as output:
            temporary_path = Path(output.name)
            json.dump(snapshot, output, ensure_ascii=False, indent=2)
            output.write("\n")
        temporary_path.replace(args.output)
    except subprocess.CalledProcessError:
        print("Indexing failed: Git could not read the pinned snapshot.", file=sys.stderr)
        return 1
    except (OSError, ValueError, subprocess.SubprocessError) as error:
        print(f"Indexing failed: {error}", file=sys.stderr)
        return 1
    finally:
        if temporary_path is not None:
            temporary_path.unlink(missing_ok=True)
    print(json.dumps({"commit": snapshot["commit"], **snapshot["counts"]}))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
