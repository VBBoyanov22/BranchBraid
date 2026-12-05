"""Language detection and initial structural adapters for Git source blobs."""

from bisect import bisect_right
from functools import lru_cache
from pathlib import PurePosixPath
import posixpath
import re

from pygments.lexers import get_lexer_for_filename
from pygments.util import ClassNotFound
from tree_sitter_language_pack import get_parser


LANGUAGES = {
    ".py": "python", ".pyw": "python",
    ".js": "javascript", ".jsx": "javascript", ".mjs": "javascript", ".cjs": "javascript",
    ".ts": "typescript", ".mts": "typescript", ".cts": "typescript", ".tsx": "tsx",
    ".java": "java", ".go": "go", ".rs": "rust", ".cs": "csharp",
    ".c": "c", ".h": "c", ".cpp": "cpp", ".cc": "cpp", ".cxx": "cpp", ".hpp": "cpp",
    ".rb": "ruby", ".php": "php", ".kt": "kotlin", ".kts": "kotlin", ".swift": "swift",
}

DECLARATIONS = {
    "class_declaration": "class", "interface_declaration": "interface", "record_declaration": "record",
    "enum_declaration": "enum", "enum_item": "enum", "enum_specifier": "enum",
    "struct_item": "struct", "struct_specifier": "struct", "struct_declaration": "struct",
    "type_spec": "type", "type_alias_declaration": "type", "trait_item": "trait",
    "class_specifier": "class", "class": "class", "module": "module",
    "function_definition": "function", "function_declaration": "function",
    "generator_function_declaration": "function", "function_item": "function",
    "constructor_declaration": "constructor", "method_declaration": "method",
    "method_definition": "method", "method": "method", "singleton_method": "method",
}

JS_LANGUAGES = {"javascript", "typescript", "tsx"}
JS_SUFFIXES = (".ts", ".tsx", ".js", ".jsx", ".mts", ".cts", ".mjs", ".cjs")
JS_REPLACEMENTS = {".js": (".ts", ".tsx"), ".jsx": (".tsx",), ".mjs": (".mts",), ".cjs": (".cts",)}


@lru_cache(maxsize=1024)
def detect_language(path: str) -> str:
    suffix = PurePosixPath(path).suffix.lower()
    if suffix in LANGUAGES:
        return LANGUAGES[suffix]
    try:
        lexer = get_lexer_for_filename(path)
        return lexer.aliases[0] if lexer.aliases else "text"
    except ClassNotFound:
        return "text"


@lru_cache(maxsize=None)
def parser_for(language: str):
    return get_parser(language)


def span_for(starts, start, end):
    return {
        "start_byte": start, "end_byte": end,
        "start_line": bisect_right(starts, start),
        "end_line": bisect_right(starts, max(start, end - 1)),
    }


def declaration_name(node, language):
    name = node.child_by_field_name("name")
    if name is None and language in {"c", "cpp"} and node.type == "function_definition":
        name = node.child_by_field_name("declarator")
        while name is not None and name.type not in {
            "identifier", "field_identifier", "qualified_identifier", "operator_name", "destructor_name",
        }:
            name = name.child_by_field_name("declarator")
    if name is None and language == "kotlin":
        name = next((child for child in node.named_children
                     if child.type in {"type_identifier", "simple_identifier"}), None)
    if name is None and language == "rust" and node.type == "impl_item":
        name = node.child_by_field_name("type")
    return name


def java_qualified_name(node):
    """Read identifier leaves only, ignoring comments and whitespace around dots."""
    if node.type == "identifier":
        return node.text.decode("utf-8")
    return ".".join(java_qualified_name(child) for child in node.named_children
                    if child.type in {"identifier", "scoped_identifier"})


def analyze_source(data: bytes, language: str, suffix: str):
    starts = [0, *(match.end() for match in re.finditer(rb"\r\n|\n|\r", data))]
    # Line ranges allow retrieval to address even files without a structural parser.
    chunks = [span_for(starts, start, starts[i + 80] if i + 80 < len(starts) else len(data))
              for i, start in enumerate(starts) if i % 80 == 0 and start < len(data)]
    if suffix not in LANGUAGES or language == "python":
        return "text_only", [], [], chunks, ""

    offset = 3 if data.startswith(b"\xef\xbb\xbf") else 0
    tree = parser_for(language).parse(data[offset:])
    symbols = []
    imports = []
    package = ""
    stack = [(tree.root_node, "")]
    while stack:
        node, scope = stack.pop()
        if node.is_error or node.is_missing:
            continue
        kind = DECLARATIONS.get(node.type)
        if language in JS_LANGUAGES and node.type == "variable_declarator":
            value = node.child_by_field_name("value")
            if value is not None and value.type in {"arrow_function", "function_expression", "generator_function"}:
                kind = "function"
        if kind or (language == "rust" and node.type == "impl_item"):
            name = declaration_name(node, language)
            if name is not None and not name.has_error:
                label = name.text.decode("utf-8")
                scope = f"{scope}.{label}" if scope else label
                if kind:
                    symbols.append({
                        "qualified_name": scope, "kind": kind,
                        "span": span_for(starts, node.start_byte + offset, node.end_byte + offset),
                    })
        if language == "java" and node.type in {"import_declaration", "package_declaration"} and not node.has_error:
            name_node = next((child for child in node.named_children
                              if child.type in {"identifier", "scoped_identifier"}), None)
            if name_node is not None:
                name = java_qualified_name(name_node)
                if node.type == "package_declaration":
                    package = name
                else:
                    if any(child.type == "asterisk" for child in node.children):
                        name += ".*"
                    if any(child.type == "static" for child in node.children):
                        name = "static " + name
                    imports.append((name, span_for(starts, node.start_byte + offset, node.end_byte + offset)))
        if language in JS_LANGUAGES and node.type in {"import_statement", "export_statement"}:
            source = node.child_by_field_name("source")
            if source is not None and source.type == "string" and not source.has_error:
                literal = source.text.decode("utf-8")[1:-1]
                imports.append((literal, span_for(starts, node.start_byte + offset, node.end_byte + offset)))
        stack.extend((child, scope) for child in reversed(node.named_children))

    return "partial" if tree.root_node.has_error else "parsed", symbols, imports, chunks, package


def js_import_candidates(path: str, name: str, tracked: set[str]) -> list[str]:
    if not name.startswith(("./", "../")):
        return []
    target = posixpath.normpath(posixpath.join(posixpath.dirname(path), name))
    if target in tracked:
        return [target]
    suffix = PurePosixPath(target).suffix
    if suffix:
        options = [target[:-len(suffix)] + extension for extension in JS_REPLACEMENTS.get(suffix, ())]
    else:
        options = [target + extension for extension in JS_SUFFIXES]
        options.extend(posixpath.join(target, "index" + extension) for extension in JS_SUFFIXES)
    return [candidate for candidate in options if candidate in tracked]
