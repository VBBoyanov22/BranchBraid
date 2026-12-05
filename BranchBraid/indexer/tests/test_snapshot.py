import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

from indexer import snapshot

from indexer.snapshot import build_snapshot


class SnapshotTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.repo = Path(temporary.name)
        self.git("init", "-q")
        self.git("config", "user.name", "Fixture")
        self.git("config", "user.email", "fixture@example.test")

    def git(self, *args):
        return subprocess.check_output(["git", "-C", str(self.repo), *args], text=True).strip()

    def write(self, name, data):
        file = self.repo / name
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_bytes(data)

    def commit(self):
        self.git("add", "-A")
        self.git("-c", "commit.gpgsign=false", "commit", "-qm", "Fixture")
        return self.git("rev-parse", "HEAD")

    def test_configured_python_roots_and_ambiguous_siblings(self):
        self.write("pyproject.toml", b'[tool.setuptools.packages.find]\nwhere = ["src", "plugins"]\n')
        self.write("src/pkg/cli.py", b'from . import sibling, duplicate\nfrom pkg.sibling import run\n')
        self.write("src/pkg/sibling.py", b'def run(): pass\n')
        self.write("src/pkg/duplicate.py", b'pass\n')
        self.write("plugins/pkg/duplicate.py", b'pass\n')
        result = build_snapshot(self.repo, self.commit())
        self.assertEqual([edge["target"] for edge in result["edges"]], ["src/pkg/sibling.py"] * 2)
        unresolved, = result["unresolved_imports"]
        self.assertEqual((unresolved["import"], unresolved["reason"]), (".duplicate", "ambiguous"))

    def test_java_imports_use_declared_package_and_exact_local_type(self):
        self.write("odd/location/Thing.java", b"package demo.lib; public class Thing {}")
        self.write("app/Use.java", b"package app;\nimport demo /* ignored */ .lib.Thing;\nimport static demo.lib.Thing.member;\nimport demo.lib.*;\nclass Use {}")
        commit = self.commit()
        first = build_snapshot(self.repo, commit, public_source=True)
        self.assertEqual([(edge["target"], edge["span"]["start_line"]) for edge in first["edges"]],
                         [("odd/location/Thing.java", 2), ("odd/location/Thing.java", 3)])
        self.assertEqual(first["unresolved_imports"][0]["import"], "demo.lib.*")
        self.write("second/Thing.java", b"package demo.lib; class Thing {}")
        second = self.commit()
        update = build_snapshot(self.repo, second, public_source=True, previous=first)
        self.assertEqual(update, build_snapshot(self.repo, second, public_source=True))
        self.assertEqual(update["edges"], [])
        self.assertEqual([edge["reason"] for edge in update["unresolved_imports"]].count("ambiguous"), 2)

    def test_source_excerpts_are_explicit_and_bounded(self):
        self.write("app.py", b"# public marker\r\n" + b"x" * 8300 + b"# outside")
        self.write(".env", b"secret=excluded")
        commit = self.commit()
        private = build_snapshot(self.repo, commit)
        public = build_snapshot(self.repo, commit, public_source=True)
        self.assertNotIn("source_excerpt", private["files"][0])
        entry, = public["files"]
        self.assertEqual(len(entry["source_excerpt"].encode()), 8192)
        self.assertIn("public marker", entry["source_excerpt"])
        self.assertNotIn("outside", entry["source_excerpt"])
        self.assertTrue(entry["source_excerpt_truncated"])

    def test_incremental_parse_reuses_199_unchanged_files(self):
        for number in range(200):
            self.write(f"module{number}.py", f"def fn{number}(): pass\n".encode())
        first = build_snapshot(self.repo, self.commit(), public_source=True)
        self.write("module75.py", b"def changed(): pass\n")
        second = self.commit()
        with patch.object(snapshot, "parse_python", wraps=snapshot.parse_python) as parser:
            incremental = build_snapshot(self.repo, second, public_source=True, previous=first)
            self.assertEqual(parser.call_count, 1)
        self.assertEqual(build_snapshot(self.repo, second, public_source=True), incremental)
        with patch.object(snapshot, "parse_python", wraps=snapshot.parse_python) as parser:
            build_snapshot(self.repo, second, public_source=True, previous={**first, "parser_profile": {}})
            self.assertEqual(parser.call_count, 200)

    def test_incremental_relinks_added_renamed_deleted_files_and_changed_packages(self):
        self.write("pkg/client.py", b"from . import sibling\nimport pkg.added\n")
        self.write("pkg/sibling.py", b"def run(): pass\n")
        self.write("src/demo/service.py", b"def custom(): pass\n")
        self.write("app.ts", b"import { old } from './old';\nimport { fresh } from './fresh';\n")
        self.write("old.ts", b"export const old = 1;\n")
        first = build_snapshot(self.repo, self.commit(), public_source=True)
        (self.repo / "pkg/sibling.py").unlink()
        (self.repo / "old.ts").rename(self.repo / "fresh.ts")
        self.write("pkg/added.py", b"def run(): pass\n")
        self.write("pyproject.toml", b'[tool.setuptools.packages.find]\nwhere = ["src"]\n')
        second = self.commit()
        with patch.object(snapshot, "parse_python", wraps=snapshot.parse_python) as parser:
            incremental = build_snapshot(self.repo, second, public_source=True, previous=first)
            self.assertEqual(parser.call_count, 2)
        clean = build_snapshot(self.repo, second, public_source=True)
        self.assertEqual(incremental, clean)
        self.assertEqual({"pkg/added.py", "fresh.ts"}, {edge["target"] for edge in clean["edges"]})
        private = build_snapshot(self.repo, second, previous=first)
        self.assertTrue(all("source_excerpt" not in file for file in private["files"]))

    def test_reads_pinned_objects_and_preserves_original_evidence_bytes(self):
        self.write("pkg/__init__.py", b"")
        self.write("pkg/service.py", b"def run():\n    return 1\n")
        source = b"\xef\xbb\xbf# caf\xc3\xa9\r\nfrom .service import run\r\nasync def main():\r\n    return run()\r\n"
        self.write("pkg/entry.py", source)
        self.write("ignored.py", b"version https://git-lfs.github.com/spec/v1\n")
        self.write("broken.py", b"def !\n")
        (self.repo / "linked.py").symlink_to("pkg/service.py")
        pinned = self.commit()

        self.write("pkg/entry.py", b"# uncommitted change")
        result = build_snapshot(self.repo, pinned)

        edge, = result["edges"]
        self.assertEqual(edge["target"], "pkg/service.py")
        span = edge["span"]
        self.assertEqual(span["start_line"], 2)
        self.assertEqual(source[span["start_byte"]:span["end_byte"]], b"from .service import run")
        records = {record["path"]: record for record in result["files"]}
        self.assertEqual(records["pkg/entry.py"]["symbols"][0]["qualified_name"], "pkg.entry.main")
        self.assertEqual(records["broken.py"]["parse_status"], "syntax_error")
        self.assertEqual(result["skipped"]["lfs_pointer"], 1)
        self.assertEqual(result["skipped"]["non_regular"], 1)

    def test_snapshot_relinks_after_rename_and_keeps_old_commit_reproducible(self):
        self.write("api.py", b"import service\n")
        self.write("service.py", b"def run():\n    pass\n")
        first = self.commit()
        original = build_snapshot(self.repo, first)

        (self.repo / "service.py").rename(self.repo / "renamed.py")
        second = self.commit()
        result = build_snapshot(self.repo, second)
        self.assertEqual(result["edges"], [])
        self.assertEqual(result["unresolved_imports"][0]["reason"], "no_local_module")
        self.assertEqual(build_snapshot(self.repo, first), original)

    def test_cli_writes_complete_snapshot_and_keeps_it_if_next_run_fails(self):
        self.write("main.py", b"def run():\n    pass\n")
        pinned = self.commit()
        destination = self.repo / "snapshot.json"
        command = [sys.executable, "-m", "indexer.snapshot", "--repo", str(self.repo), "--output", str(destination)]
        result = subprocess.run([*command, "--commit", pinned], capture_output=True, check=True)
        published = destination.read_bytes()
        self.assertEqual(json.loads(result.stdout)["parsed_files"], 1)
        self.assertEqual(json.loads(published)["commit"], pinned)

        failed = subprocess.run([*command, "--commit", "HEAD"], capture_output=True)
        self.assertEqual(failed.returncode, 1)
        self.assertEqual(destination.read_bytes(), published)

    def test_indexes_mixed_languages_and_unrecognized_text_in_one_snapshot(self):
        typescript = b'\xef\xbb\xbfimport { greet } from "./greet.js";\r\nexport const run = () => greet();\r\n'
        self.write("app.ts", typescript)
        self.write("greet.ts", b"export function greet() {}\n")
        self.write("Demo.java", b"class Demo { void run() {} }\n")
        self.write("main.go", b"package main\nfunc run() {}\n")
        self.write("lib.rs", b"struct Demo; impl Demo { fn run() {} }\n")
        self.write("main.cpp", b"int run() { return 0; }\n")
        self.write("unknown.examplebranchbraid", b"example document\n")
        self.write(".env", b"SECRET=example\n")
        self.write("image.png", b"\0image")
        result = build_snapshot(self.repo, self.commit())
        records = {record["path"]: record for record in result["files"]}

        self.assertEqual(result["pipeline"], "polyglot-v4")
        self.assertEqual(result["counts"]["indexed_files"], 7)
        self.assertEqual(result["counts"]["parsed_files"], 6)
        self.assertEqual(result["skipped"], {"sensitive_path": 1, "binary": 1})
        self.assertEqual(result["languages"]["typescript"], {"files": 2, "parsed_files": 2})
        self.assertEqual(records["unknown.examplebranchbraid"]["parse_status"], "text_only")
        self.assertEqual(records["unknown.examplebranchbraid"]["chunks"][0]["end_line"], 1)
        for file in ("app.ts", "Demo.java", "main.go", "lib.rs", "main.cpp"):
            self.assertTrue(any(sym["qualified_name"].endswith("run") for sym in records[file]["symbols"]), file)
        edge, = result["edges"]
        self.assertEqual(edge["target"], "greet.ts")
        self.assertEqual(edge["kind"], "js_import")
        span = edge["span"]
        self.assertEqual(typescript[span["start_byte"]:span["end_byte"]],
                         b'import { greet } from "./greet.js";')
