#!/usr/bin/env python3
"""Track C of the quiz module benchmark: static API metrics per commit.

Measures, for any commit and without checking it out:

* OpenAPI coverage: quiz controller operations (HTTP method and path) compared with the operations in the
  committed OpenAPI specification.
* Manual integration code in the quiz client (src/main/webapp/app/quiz), split into the categories of
  decision D24: HTTP code (methods with a manual quiz call), wire models (body types, followed through their
  properties, parents, and subclasses), mapping code (functions that convert between generated quiz models and
  hand-written types), and domain models (reported, not counted). Mapping code for generated models of other
  APIs is reported separately and not counted, like manual calls to other modules.

Usage:
    track_c.py measure --out DIR [--commits REV ...] [--timeline] [--force]
    track_c.py report --out DIR

`measure` writes one JSON file per commit to DIR/commits/. `report` reads them and writes
DIR/timeline.csv and DIR/summary.md. The defaults below are the commits of decision D25.
"""

from __future__ import annotations

import argparse
import csv
import hashlib
import json
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
from dataclasses import dataclass
from pathlib import Path

import yaml

RELATIONAL_BASELINE = "43bafcee17c"
# Track C candidate (2026-12-09): #14438 completes the quiz OpenAPI coverage. It changes no server runtime behavior (only
# the spec, the generated client, an architecture test, and one OpenAPI annotation), so Tracks A and B stay on
# 8325896e0b4 and this constant is not derived from the branch base, which Track A uses as its measured commit.
CANDIDATE = "8d947604b7d"
COMMIT_PAIRS = ["907d2609899", "8d58858f353", "96cacfdd43f", "8d947604b7d"]

SPEC_PATHS = ["config/openapi/openapi.yaml", "openapi/openapi.yaml"]
OPENAPI_GRADLE = "gradle/openapi.gradle"
CONTROLLER_DIR = "src/main/java/de/tum/cit/aet/artemis/quiz/web"
CLIENT_DIR = "src/main/webapp/app/quiz"
QUIZ_API_PREFIX = "/api/quiz/"
# Paths whose changes can change a Track C metric; used to select the timeline commits.
TIMELINE_PATHS = [CLIENT_DIR, CONTROLLER_DIR, OPENAPI_GRADLE, *SPEC_PATHS]
# Decision D24: this client file calls modeling endpoints, not quiz endpoints.
EXCLUDED_CLIENT_FILES = {"apollon-diagram.service.ts"}

HTTP_METHODS = ("get", "post", "put", "delete", "patch", "head", "options")
MAPPING_ANNOTATIONS = {"GetMapping": "GET", "PostMapping": "POST", "PutMapping": "PUT", "DeleteMapping": "DELETE", "PatchMapping": "PATCH", "RequestMapping": None}
SCRIPT_VERSION = hashlib.sha256(Path(__file__).read_bytes()).hexdigest()[:12]


# ---------------------------------------------------------------------------------------------------------------------
# git helpers


def git(*args: str, check: bool = True) -> str:
    result = subprocess.run(["git", *args], cwd=REPO_ROOT, capture_output=True, text=True)
    if check and result.returncode != 0:
        raise RuntimeError(f"git {' '.join(args)} failed: {result.stderr.strip()}")
    return result.stdout


def file_exists(commit: str, path: str) -> bool:
    return subprocess.run(["git", "cat-file", "-e", f"{commit}:{path}"], cwd=REPO_ROOT, capture_output=True).returncode == 0


def show(commit: str, path: str) -> str:
    return git("show", f"{commit}:{path}")


def list_files(commit: str, directory: str) -> list[str]:
    return [line for line in git("ls-tree", "-r", "--name-only", commit, "--", directory).splitlines() if line]


REPO_ROOT = Path(subprocess.run(["git", "rev-parse", "--show-toplevel"], capture_output=True, text=True, check=True).stdout.strip())


# ---------------------------------------------------------------------------------------------------------------------
# Path normalization


def normalize_path(path: str) -> str:
    """Normalizes a request path so that controller and specification paths are comparable."""
    path = "/" + path.strip().strip("/")
    path = re.sub(r"/+", "/", path)
    return re.sub(r"\{[^}]*\}", "{}", path)


def ant_pattern_to_regex(pattern: str) -> re.Pattern[str]:
    """Converts a springdoc paths-to-exclude pattern (Ant style) into a regular expression."""
    regex = ""
    i = 0
    while i < len(pattern):
        if pattern.startswith("**", i):
            regex += ".*"
            i += 2
        elif pattern[i] == "*":
            regex += "[^/]*"
            i += 1
        else:
            regex += re.escape(pattern[i])
            i += 1
    return re.compile(f"^{regex}$")


# ---------------------------------------------------------------------------------------------------------------------
# OpenAPI specification


def spec_contents(commit: str) -> tuple[str | None, set[tuple[str, str]], set[str]]:
    """Returns (specification path, quiz operations, schemas that quiz operations use directly or through other schemas)."""
    for path in SPEC_PATHS:
        if file_exists(commit, path):
            spec = yaml.load(show(commit, path), Loader=getattr(yaml, "CSafeLoader", yaml.SafeLoader)) or {}
            quiz_items = [item for api_path, item in (spec.get("paths") or {}).items() if api_path.startswith(QUIZ_API_PREFIX)]
            operations = set()
            for api_path, item in (spec.get("paths") or {}).items():
                if not api_path.startswith(QUIZ_API_PREFIX):
                    continue
                for method in item:
                    if method in HTTP_METHODS:
                        operations.add((method.upper(), normalize_path(api_path)))
            return path, operations, referenced_schemas(quiz_items, (spec.get("components") or {}).get("schemas") or {})
    return None, set(), set()


def referenced_schemas(roots: list, schemas: dict) -> set[str]:
    """Names of the component schemas that the roots reference, followed through the referenced schemas."""
    found: set[str] = set()
    pending = list(roots)
    while pending:
        node = pending.pop()
        if isinstance(node, dict):
            for key, value in node.items():
                if key == "$ref" and isinstance(value, str) and value.startswith("#/components/schemas/"):
                    name = value.rsplit("/", 1)[1]
                    if name not in found:
                        found.add(name)
                        pending.append(schemas.get(name))
                else:
                    pending.append(value)
        elif isinstance(node, list):
            pending.extend(node)
    return found


def springdoc_configuration(commit: str) -> tuple[list[str], list[str]]:
    """Returns (packages to scan, paths to exclude) from gradle/openapi.gradle at the commit."""
    if not file_exists(commit, OPENAPI_GRADLE):
        return [], []
    text = show(commit, OPENAPI_GRADLE)

    def values(name: str) -> list[str]:
        match = re.search(rf"-Dspringdoc\.{name}=([^\"']+)", text)
        return [value.strip() for value in match.group(1).split(",") if value.strip()] if match else []

    return values("packages-to-scan"), values("paths-to-exclude")


# ---------------------------------------------------------------------------------------------------------------------
# Java controllers


def strip_java_comments(source: str) -> str:
    """Removes comments but keeps string literals (including text blocks) intact."""
    out = []
    i = 0
    length = len(source)
    while i < length:
        if source.startswith('"""', i):
            end = source.find('"""', i + 3)
            end = length if end == -1 else end + 3
            out.append(source[i:end])
            i = end
        elif source[i] in "\"'":
            quote = source[i]
            j = i + 1
            while j < length and source[j] != quote:
                j += 2 if source[j] == "\\" else 1
            out.append(source[i : j + 1])
            i = j + 1
        elif source.startswith("//", i):
            end = source.find("\n", i)
            i = length if end == -1 else end
        elif source.startswith("/*", i):
            end = source.find("*/", i + 2)
            i = length if end == -1 else end + 2
        else:
            out.append(source[i])
            i += 1
    return "".join(out)


def balanced_arguments(text: str, open_index: int) -> str:
    """Returns the text inside the parentheses that open at open_index."""
    depth = 0
    i = open_index
    while i < len(text):
        char = text[i]
        if char in "\"'":
            j = i + 1
            while j < len(text) and text[j] != char:
                j += 2 if text[j] == "\\" else 1
            i = j + 1
            continue
        if char == "(":
            depth += 1
        elif char == ")":
            depth -= 1
            if depth == 0:
                return text[open_index + 1 : i]
        i += 1
    raise ValueError("unbalanced parentheses")


def split_top_level(text: str) -> list[str]:
    parts, depth, current, i = [], 0, [], 0
    while i < len(text):
        char = text[i]
        if char in "\"'":
            j = i + 1
            while j < len(text) and text[j] != char:
                j += 2 if text[j] == "\\" else 1
            current.append(text[i : j + 1])
            i = j + 1
            continue
        if char in "({[":
            depth += 1
        elif char in ")}]":
            depth -= 1
        if char == "," and depth == 0:
            parts.append("".join(current))
            current = []
        else:
            current.append(char)
        i += 1
    if "".join(current).strip():
        parts.append("".join(current))
    return parts


@dataclass
class MappingArguments:
    paths: list[str]
    methods: list[str]
    unresolved: list[str]


def parse_mapping_arguments(arguments: str) -> MappingArguments:
    paths: list[str] = []
    methods: list[str] = []
    unresolved: list[str] = []
    for part in split_top_level(arguments):
        part = part.strip()
        match = re.match(r"^(\w+)\s*=\s*(.*)$", part, re.S)
        name, value = (match.group(1), match.group(2)) if match else ("value", part)
        if name in ("value", "path"):
            literals = re.findall(r'"((?:[^"\\]|\\.)*)"', value)
            if not literals and value.strip() not in ("", "{}"):
                unresolved.append(value.strip())
            paths.extend(literals)
        elif name == "method":
            methods.extend(re.findall(r"RequestMethod\.(\w+)", value))
    return MappingArguments(paths, methods, unresolved)


@dataclass(frozen=True)
class ControllerOperation:
    method: str
    path: str
    raw_path: str
    controller: str
    handler: str
    hidden: bool


def method_body_start(text: str, start: int) -> int:
    """Returns the index of the first '{' at parenthesis depth 0 after start (the method body), skipping literals."""
    depth = 0
    i = start
    while i < len(text):
        char = text[i]
        if char in "\"'":
            j = i + 1
            while j < len(text) and text[j] != char:
                j += 2 if text[j] == "\\" else 1
            i = j + 1
            continue
        if char == "(":
            depth += 1
        elif char == ")":
            depth -= 1
        elif char in "{;" and depth == 0:
            return i
        i += 1
    return len(text)


def method_name(header: str) -> str:
    """Returns the method name of a member header that ends right before the method body."""
    header = re.sub(r"\s*throws\s+[\w.,\s]+$", "", header.rstrip())
    if not header.endswith(")"):
        return "?"
    depth = 0
    for i in range(len(header) - 1, -1, -1):
        if header[i] == ")":
            depth += 1
        elif header[i] == "(":
            depth -= 1
            if depth == 0:
                name = re.search(r"(\w+)\s*$", header[:i])
                return name.group(1) if name else "?"
    return "?"


def controller_operations(commit: str) -> tuple[list[ControllerOperation], list[str]]:
    operations: list[ControllerOperation] = []
    warnings: list[str] = []
    for file in list_files(commit, CONTROLLER_DIR):
        if not file.endswith(".java"):
            continue
        source = strip_java_comments(show(commit, file))
        class_match = re.search(r"\b(?:class|interface)\s+(\w+)", source)
        if not class_match or not re.search(r"@(RestController|Controller)\b", source[: class_match.start()]):
            continue
        package_match = re.search(r"^\s*package\s+([\w.]+)\s*;", source, re.M)
        controller = f"{package_match.group(1)}.{class_match.group(1)}" if package_match else class_match.group(1)

        prefixes = [""]
        class_header = source[: class_match.start()]
        class_mapping = re.search(r"@RequestMapping\s*\(", class_header)
        if class_mapping:
            arguments = parse_mapping_arguments(balanced_arguments(class_header, class_mapping.end() - 1))
            prefixes = arguments.paths or [""]
            warnings.extend(f"{file}: unresolved class mapping {value}" for value in arguments.unresolved)

        body = source[class_match.end() :]
        for match in re.finditer(r"@(GetMapping|PostMapping|PutMapping|DeleteMapping|PatchMapping|RequestMapping)\b(\s*\()?", body):
            annotation = match.group(1)
            arguments = parse_mapping_arguments(balanced_arguments(body, match.end() - 1)) if match.group(2) else MappingArguments([""], [], [])
            if not arguments.paths and not arguments.unresolved:
                arguments.paths = [""]
            warnings.extend(f"{file}: unresolved method mapping {value}" for value in arguments.unresolved)
            methods = [MAPPING_ANNOTATIONS[annotation]] if MAPPING_ANNOTATIONS[annotation] else (arguments.methods or ["ANY"])

            # The member header runs from the end of the previous member to the method body; it holds all annotations.
            header_start = max(body.rfind(";", 0, match.start()), body.rfind("}", 0, match.start())) + 1
            header = body[header_start : method_body_start(body, match.start())]
            handler = method_name(header)
            hidden = bool(re.search(r"@Hidden\b|@Operation\s*\([^)]*hidden\s*=\s*true", header))

            for prefix in prefixes:
                for path in arguments.paths:
                    raw_path = "/" + (prefix.strip("/") + "/" + path.strip("/")).strip("/")
                    for method in methods:
                        operations.append(ControllerOperation(method, normalize_path(raw_path), raw_path, controller, handler, hidden))
    return operations, warnings


# ---------------------------------------------------------------------------------------------------------------------
# Client


def extract_tree(commit: str, directory: str, target: Path) -> None:
    archive = subprocess.run(["git", "archive", "--format=tar", commit, "--", directory], cwd=REPO_ROOT, capture_output=True, check=True).stdout
    with tempfile.TemporaryFile() as handle:
        handle.write(archive)
        handle.seek(0)
        with tarfile.open(fileobj=handle) as tar:
            tar.extractall(target, filter="data")


def lines_of_code(root: Path) -> dict[str, int]:
    """Returns code lines (no blanks, no comments) per file relative to root, as counted by scc."""
    if not root.exists():
        return {}
    result = subprocess.run(["scc", "--by-file", "--format", "json", "--no-cocomo", str(root)], capture_output=True, text=True, check=True)
    counts: dict[str, int] = {}
    for language in json.loads(result.stdout):
        for file in language.get("Files") or []:
            counts[str(Path(file["Location"]).resolve().relative_to(root.resolve()))] = file["Code"]
    return counts


EXPORTED_TYPE = re.compile(r"export\s+(?:declare\s+)?(?:abstract\s+)?(?:class|interface|type|enum)\s+(\w+)")
IMPORT_STATEMENT = re.compile(r"import\s+(?:type\s+)?\{([^}]*)\}\s+from\s+['\"]([^'\"]+)['\"]", re.S)


def http_field_names(source: str) -> set[str]:
    names = set(re.findall(r"(\w+)\s*=\s*inject\(\s*HttpClient\s*\)", source))
    names |= set(re.findall(r"(?:private|protected|public)\s+(?:readonly\s+)?(\w+)\s*:\s*HttpClient\b", source))
    return names


def string_fields(source: str) -> dict[str, str]:
    fields = {}
    for name, value in re.findall(r"(?:private|protected|public|readonly|static|\s)\s*(\w+)\s*(?::\s*string\s*)?=\s*[`'\"]([^`'\"]*)[`'\"]", source):
        fields.setdefault(name, value)
    return fields


TS_KEYWORDS = {"if", "for", "while", "switch", "catch", "return", "function", "constructor"}


def matching_brace(source: str, open_index: int) -> int:
    depth = 0
    for i in range(open_index, len(source)):
        if source[i] == "{":
            depth += 1
        elif source[i] == "}":
            depth -= 1
            if depth == 0:
                return i
    return len(source) - 1


def enclosing_method(source: str, position: int) -> tuple[int, int, str] | None:
    """Best effort: (start, end, parameter text) of the class method that contains position."""
    for candidate in reversed(list(re.finditer(r"(\w+)\s*\(([^()]*)\)\s*(?::\s*[^{;=]+)?\{", source[:position]))):
        if candidate.group(1) in TS_KEYWORDS:
            continue
        end = matching_brace(source, candidate.end() - 1)
        if end >= position:
            line_start = source.rfind("\n", 0, candidate.start()) + 1
            return line_start, end, candidate.group(2)
    return None


def enclosing_parameters(source: str, position: int) -> dict[str, str]:
    """Best effort: parameter names and types of the method that contains position."""
    method = enclosing_method(source, position)
    if not method:
        return {}
    parameters = {}
    for parameter in split_top_level(method[2]):
        match = re.match(r"\s*(?:readonly\s+)?(\w+)\??\s*:\s*(.+?)\s*(?:=.*)?$", parameter, re.S)
        if match:
            parameters[match.group(1)] = match.group(2)
    return parameters


def code_lines(text: str) -> int:
    """Counts lines that are neither blank nor comment-only (same rule as scc for simple cases)."""
    count, in_block = 0, False
    for line in text.splitlines():
        stripped = line.strip()
        if in_block:
            if "*/" in stripped:
                in_block = False
            continue
        if not stripped or stripped.startswith("//"):
            continue
        if stripped.startswith("/*"):
            in_block = "*/" not in stripped
            continue
        count += 1
    return count


def type_identifiers(type_text: str) -> set[str]:
    builtins = {"Observable", "HttpResponse", "Array", "Partial", "Record", "Map", "Set", "Promise", "Blob", "FormData", "HttpParams", "HttpHeaders", "Date", "File"}
    return {name for name in re.findall(r"\b([A-Z]\w*)\b", type_text) if name not in builtins}


def skip_literal(source: str, i: int) -> int:
    """If a string, template literal, or comment starts at i, returns the index after it; otherwise returns i."""
    if source.startswith("//", i):
        end = source.find("\n", i)
        return len(source) if end == -1 else end
    if source.startswith("/*", i):
        end = source.find("*/", i + 2)
        return len(source) if end == -1 else end + 2
    quote = source[i]
    if quote in "'\"":
        j = i + 1
        while j < len(source) and source[j] not in (quote, "\n"):
            j += 2 if source[j] == "\\" else 1
        return j + 1
    if quote == "`":
        j = i + 1
        while j < len(source) and source[j] != "`":
            if source[j] == "\\":
                j += 2
            elif source.startswith("${", j):
                j = closing_bracket(source, j + 1) + 1
            else:
                j += 1
        return j + 1
    return i


def closing_bracket(source: str, open_index: int) -> int:
    """Returns the index of the bracket that closes the one at open_index, skipping strings, templates, and comments."""
    depth, i = 0, open_index
    while i < len(source):
        after_literal = skip_literal(source, i)
        if after_literal != i:
            i = after_literal
            continue
        if source[i] in "{([":
            depth += 1
        elif source[i] in "})]":
            depth -= 1
            if depth == 0:
                return i
        i += 1
    return len(source) - 1


def strip_ts_comments(source: str) -> str:
    """Removes comments but keeps their line breaks, so line numbers stay the same."""
    out, i = [], 0
    while i < len(source):
        after_literal = skip_literal(source, i)
        if after_literal == i:
            out.append(source[i])
            i += 1
        else:
            literal = source[i:after_literal]
            out.append("\n" * literal.count("\n") if source.startswith(("//", "/*"), i) else literal)
            i = after_literal
    return "".join(out)


def top_level_lines(body: str) -> list[str]:
    """Lines of a class or interface body that start at nesting depth 0 (member declarations, not method bodies)."""
    lines, depth, i, line_start = [], 0, 0, 0
    start_depth = 0
    while i <= len(body):
        if i == len(body) or body[i] == "\n":
            if start_depth == 0:
                lines.append(body[line_start:i])
            line_start, start_depth = i + 1, depth
            i += 1
            continue
        after_literal = skip_literal(body, i)
        if after_literal != i and not body.startswith("//", i):
            i = after_literal
            continue
        if body[i] in "{([":
            depth += 1
        elif body[i] in "})]":
            depth -= 1
        i += 1
    return lines


TYPE_DECLARATION = re.compile(r"\b(?:class|interface)\s+(\w+)\s*(?:<[^{]*?>)?\s*((?:extends|implements)[^{]*)?\{")
TYPE_ALIAS = re.compile(r"\btype\s+(\w+)\s*(?:<[^=]*>)?\s*=\s*([^;]+);")
MEMBER = re.compile(r"^\s*(?:(?:public|private|protected|readonly|declare|override)\s+)*(\w+)[?!]?\s*:\s*(.+?)\s*(?:=.*)?;?\s*$")


@dataclass
class TypeDeclaration:
    members: set[str]
    parents: set[str]


def type_declarations(source: str) -> dict[str, TypeDeclaration]:
    """Classes, interfaces, and type aliases with the types of their non-static properties and their parent types."""
    source = strip_ts_comments(source)
    declarations: dict[str, TypeDeclaration] = {}
    for match in TYPE_DECLARATION.finditer(source):
        body = source[match.end() : closing_bracket(source, match.end() - 1)]
        members: set[str] = set()
        for line in top_level_lines(body):
            member = MEMBER.match(line)
            # MEMBER does not match static members (static is no modifier it accepts): they are not serialized.
            if member and "(" not in line[: line.index(":")]:
                members |= type_identifiers(member.group(2))
        # Parents are the named types, not their type arguments: a service that extends PagingService<QuizExercise> is no subclass of QuizExercise.
        heritage = match.group(2) or ""
        while (without_arguments := re.sub(r"<[^<>]*>", "", heritage)) != heritage:
            heritage = without_arguments
        declarations.setdefault(match.group(1), TypeDeclaration(members, type_identifiers(heritage)))
    for match in TYPE_ALIAS.finditer(source):
        declarations.setdefault(match.group(1), TypeDeclaration(type_identifiers(match.group(2)), set()))
    return declarations


def wire_type_closure(seeds: set[str], declarations: dict[str, TypeDeclaration], exported: dict[str, str]) -> set[str]:
    """Decision D24, wire models: a body type serializes its property types, its inherited properties, and, through polymorphism,
    its subclasses. Follows all three within the hand-written quiz client types."""
    children: dict[str, set[str]] = {}
    for name, declaration in declarations.items():
        for parent in declaration.parents:
            children.setdefault(parent, set()).add(name)
    wire: set[str] = set()
    pending = list(seeds)
    while pending:
        name = pending.pop()
        if name in wire or name not in exported:
            continue
        wire.add(name)
        declaration = declarations.get(name, TypeDeclaration(set(), set()))
        pending += [*declaration.members, *declaration.parents, *children.get(name, ())]
    return wire


FUNCTION_START = re.compile(
    r"\bfunction\s+(?P<function>\w+)\s*(?:<[^>{}]*>)?\s*\("
    r"|^[ \t]*(?:(?:public|private|protected|static|async|override|get|set)\s+)*(?P<method>\w+)\s*(?:<[^>{}]*>)?\s*\("
    r"|\b(?:const|let)\s+(?P<constant>\w+)\s*(?::[^=;\n]+)?=\s*(?:async\s+)?(?:<[^>{}]*>)?\s*\("
    r"|^[ \t]*(?:(?:public|private|protected|static|readonly|override)\s+)*(?P<property>\w+)\s*(?::[^=;\n]+)?=\s*(?:async\s+)?(?:<[^>{}]*>)?\s*\(",
    re.M,
)
RETURN_TYPE = re.compile(r"\s*(?::\s*[\w<>\[\]|&,.?'\"\s]+)?\s*")
CONTROL_KEYWORDS = {"if", "for", "while", "switch", "catch", "return", "function", "with"}


@dataclass(frozen=True)
class FunctionSpan:
    name: str
    start: int
    end: int


def function_spans(source: str) -> list[FunctionSpan]:
    """Best effort: the outermost functions, methods, and arrow function constants or properties."""
    spans = []
    for match in FUNCTION_START.finditer(source):
        name = match.group("function") or match.group("method") or match.group("constant") or match.group("property")
        if name in CONTROL_KEYWORDS:
            continue
        after_parameters = closing_bracket(source, match.end() - 1) + 1
        if match.group("constant") or match.group("property"):
            arrow = re.match(r"\s*(?::\s*[^=;{}()]+)?\s*=>\s*", source[after_parameters:])
            if not arrow:
                continue
            body = after_parameters + arrow.end()
            if source.startswith("{", body):
                end = closing_bracket(source, body)
            else:
                end = body
                while end < len(source) and source[end] not in ";})]":
                    end = closing_bracket(source, end) + 1 if source[end] in "{([" else max(skip_literal(source, end), end + 1)
        else:
            return_type = RETURN_TYPE.match(source, after_parameters)
            if not source.startswith("{", return_type.end()):
                continue
            end = closing_bracket(source, return_type.end())
        spans.append(FunctionSpan(name, source.rfind("\n", 0, match.start()) + 1, end))
    outermost: list[FunctionSpan] = []
    for span in sorted(spans, key=lambda span: (span.start, -span.end)):
        if not outermost or span.start > outermost[-1].end:
            outermost.append(span)
    return outermost


def imported_names(source: str) -> list[tuple[str, str, str]]:
    """(local name, exported name, module) of every named import."""
    names = []
    for clause, module in IMPORT_STATEMENT.findall(source):
        for part in clause.split(","):
            match = re.fullmatch(r"\s*(?:type\s+)?(\w+)(?:\s+as\s+(\w+))?\s*", part)
            if match:
                names.append((match.group(2) or match.group(1), match.group(1), module))
    return names


@dataclass
class MappingFunction:
    file: str
    line: int
    name: str
    loc: int
    api: str
    generated_types: list[str]
    hand_written_types: list[str]
    called_by_mapping: bool


def mapping_functions(file: str, source: str, quiz_schemas: set[str], skipped_lines: set[int]) -> list[MappingFunction]:
    """Decision D24, mapping code: functions and methods that use a generated model and a hand-written type together, plus the plain functions of the
    same file that they call (conversion helpers). api is quiz if a generated model belongs to a quiz endpoint, otherwise other."""
    imports = imported_names(source)
    # Local name -> generated schema names. A local type alias over generated models (type X = GeneratedA | GeneratedB) is generated as well.
    generated = {local: {original} for local, original, module in imports if module.startswith("app/openapi/model")}
    if not generated:
        return []
    local_types = {name: declaration for name, declaration in type_declarations(source).items()}
    aliases = {name for name in local_types if re.search(rf"\btype\s+{name}\b", source)}
    while derived := {name: set().union(*(generated[ref] for ref in local_types[name].members & generated.keys()))
                      for name in aliases - generated.keys() if local_types[name].members & generated.keys()}:
        generated |= derived
    hand_written = {local for local, _, module in imports if module.startswith("app/") and not module.startswith("app/openapi")}
    hand_written |= local_types.keys() - generated.keys()

    code = strip_ts_comments(source)
    spans = [span for span in function_spans(code) if code.count("\n", 0, span.start) + 1 not in skipped_lines]

    def mapping(span: FunctionSpan, api: str, generated_types: list[str], hand_written_types: list[str], called: bool) -> MappingFunction:
        return MappingFunction(file, code.count("\n", 0, span.start) + 1, span.name, code_lines(code[span.start : span.end + 1]), api, generated_types,
                               hand_written_types, called)

    found: dict[FunctionSpan, MappingFunction] = {}
    for span in spans:
        identifiers = set(re.findall(r"\b[A-Z]\w*\b", code[span.start : span.end + 1]))
        generated_used, hand_written_used = identifiers & generated.keys(), identifiers & hand_written
        if generated_used and hand_written_used:
            schemas = set().union(*(generated[local] for local in generated_used))
            found[span] = mapping(span, "quiz" if schemas & quiz_schemas else "other", sorted(schemas), sorted(hand_written_used), False)
    pending = list(found)
    while pending:
        caller = pending.pop()
        text = code[caller.start : caller.end + 1]
        # A plain call (name(...), not this.name(...)) is a call of a function of the file: a conversion helper. Methods are behavior, not helpers.
        for span in spans:
            if span not in found and re.search(rf"(?<![\w.$]){re.escape(span.name)}\s*\(", text):
                found[span] = mapping(span, found[caller].api, [], [], True)
                pending.append(span)
    return sorted(found.values(), key=lambda function: function.line)


@dataclass
class HttpCall:
    file: str
    line: int
    verb: str
    target: str
    url: str
    response_types: list[str]
    body_types: list[str]
    snippet: str
    method_start_line: int
    method_loc: int


def resolve_url(source: str, position: int, url_text: str, url_fields: dict[str, str]) -> str:
    """Best effort: turns the URL argument of a call into a path template such as api/quiz/quiz-exercises/{}."""
    text = url_text.strip()
    local = re.fullmatch(r"\w+", text)
    if local:
        # A local variable: use the assignments to it in the enclosing method (the last 3000 characters suffice).
        assignments = re.findall(rf"\b{re.escape(text)}\s*=\s*([^;]+);", source[max(0, position - 3000) : position])
        text = " ".join(assignments) or text
    for name, value in url_fields.items():
        text = re.sub(rf"\$\{{\s*this\.{name}\s*\}}|this\.{name}\b", value, text)
    text = re.sub(r"\$\{[^}]*\}", "{}", text)
    match = re.search(r"api/[\w-]+(?:/[\w{}.-]*)*", text)
    return match.group(0) if match else ""


def call_target(url: str, quiz_suffixes: set[str]) -> str:
    """quiz: the URL is a quiz endpoint (quiz module prefix or a legacy prefix with a quiz controller path)."""
    if not url:
        return "unknown"
    if url.startswith("api/quiz/"):
        return "quiz"
    suffix = normalize_path(re.sub(r"^api/[\w-]+", "", url))
    return "quiz" if suffix in quiz_suffixes else "other"


def find_http_calls(file: str, source: str, quiz_suffixes: set[str]) -> list[HttpCall]:
    fields = http_field_names(source)
    if not fields:
        return []
    url_fields = string_fields(source)
    calls = []
    pattern = re.compile(rf"\bthis\.({'|'.join(map(re.escape, sorted(fields)))})\s*\.\s*(get|post|put|delete|patch|request|head)\s*(<[^()]*?>)?\s*\(")
    for match in pattern.finditer(source):
        arguments_text = balanced_arguments(source, match.end() - 1)
        arguments = split_top_level(arguments_text)
        url_text = arguments[1] if match.group(2) == "request" and len(arguments) > 1 else (arguments[0] if arguments else "")
        url = resolve_url(source, match.start(), url_text, url_fields)
        target = call_target(url, quiz_suffixes)
        response_types = sorted(type_identifiers(match.group(3) or ""))
        body_types: set[str] = set()
        if match.group(2) in ("post", "put", "patch") and len(arguments) > 1:
            body_identifier = re.match(r"\s*(\w+)", arguments[1])
            if body_identifier:
                parameter_type = enclosing_parameters(source, match.start()).get(body_identifier.group(1))
                if parameter_type:
                    body_types |= type_identifiers(parameter_type)
        line = source.count("\n", 0, match.start()) + 1
        snippet = " ".join(source[match.start() : match.end() + len(arguments_text) + 1].split())[:200]
        method = enclosing_method(source, match.start())
        method_start_line = source.count("\n", 0, method[0]) + 1 if method else line
        method_loc = code_lines(source[method[0] : method[1] + 1]) if method else 1
        calls.append(HttpCall(file, line, match.group(2).upper(), target, url, response_types, sorted(body_types), snippet, method_start_line, method_loc))
    return calls


def client_metrics(commit: str, quiz_suffixes: set[str], quiz_schemas: set[str]) -> dict:
    with tempfile.TemporaryDirectory() as temporary:
        root = Path(temporary)
        extract_tree(commit, CLIENT_DIR, root)
        client_root = root / CLIENT_DIR
        loc = lines_of_code(client_root)
        files = sorted(
            str(path.relative_to(client_root))
            for path in client_root.rglob("*.ts")
            if not path.name.endswith(".spec.ts") and path.name not in EXCLUDED_CLIENT_FILES
        ) if client_root.exists() else []
        sources = {file: (client_root / file).read_text(encoding="utf-8") for file in files}

    exported: dict[str, str] = {}
    declarations: dict[str, TypeDeclaration] = {}
    for file, source in sources.items():
        for name in EXPORTED_TYPE.findall(source):
            exported.setdefault(name, file)
        for name, declaration in type_declarations(source).items():
            declarations.setdefault(name, declaration)

    calls = [call for file, source in sources.items() for call in find_http_calls(file, source, quiz_suffixes)]
    quiz_calls = [call for call in calls if call.target == "quiz"]

    # Wire models: hand-written types that a manual quiz call sends or receives, plus hand-written DTO mirrors (types named *DTO / *Dto or
    # files named *dto*), which by convention are request or response bodies, followed through their properties, parents, and subclasses.
    seeds = {name for call in quiz_calls for name in call.response_types + call.body_types} | {name for name in exported if re.search(r"(DTO|Dto)$", name)}
    wire_types = wire_type_closure(seeds, declarations, exported)
    wire_files = {exported[name] for name in wire_types} | {file for file in files if re.search(r"(^|[-_/])dto[-_.]", file, re.I)}
    http_files = sorted({call.file for call in quiz_calls})
    wire_files = sorted(wire_files - set(http_files))

    # HTTP code counts the methods that contain a manual quiz call, not the whole service file.
    http_methods = {(call.file, call.method_start_line): call.method_loc for call in quiz_calls}
    http_loc = sum(http_methods.values())

    # Mapping code counts functions, not files. Wire model files are counted whole, and HTTP methods are already counted as HTTP code.
    mapping = [function for file, source in sources.items() if file not in wire_files
               for function in mapping_functions(file, source, quiz_schemas, {line for call_file, line in http_methods if call_file == file})]
    generated_api_users = sorted(file for file, source in sources.items() if any(module.startswith("app/openapi/api") for _, _, module in imported_names(source)))
    domain_model_files = [file for file in files if file.endswith(".model.ts") and file not in wire_files]

    def category(category_files: list[str]) -> dict:
        return {"files": category_files, "file_count": len(category_files), "loc": sum(loc.get(file, 0) for file in category_files)}

    def functions(api: str) -> dict:
        selected = [function for function in mapping if function.api == api]
        return {"functions": [function.__dict__ for function in selected], "function_count": len(selected),
                "files": sorted({function.file for function in selected}), "file_count": len({function.file for function in selected}),
                "loc": sum(function.loc for function in selected)}

    wire_loc = category(wire_files)["loc"]
    mapping_code = functions("quiz")
    return {
        "client_files": len(files),
        "client_loc": sum(loc.get(file, 0) for file in files),
        "http_calls": [call.__dict__ for call in calls],
        "manual_quiz_call_count": len(quiz_calls),
        "manual_other_call_count": sum(1 for call in calls if call.target == "other"),
        "manual_unknown_call_count": sum(1 for call in calls if call.target == "unknown"),
        "http_code": {**category(http_files), "loc": http_loc, "methods": len(http_methods), "file_loc": category(http_files)["loc"]},
        "wire_models": {**category(wire_files), "types": sorted(wire_types)},
        "mapping_code": mapping_code,
        "other_api_mapping_code": functions("other"),
        "domain_models": category(domain_model_files),
        "generated_api_users": category(generated_api_users),
        "manual_integration_loc": http_loc + wire_loc + mapping_code["loc"],
    }


# ---------------------------------------------------------------------------------------------------------------------
# Measurement


def measure_commit(commit: str) -> dict:
    sha = git("rev-parse", commit).strip()
    meta = git("show", "-s", "--format=%H%x00%ad%x00%an%x00%s", "--date=short", sha).strip().split("\x00")
    spec_path, spec_ops, quiz_schemas = spec_contents(sha)
    packages, excludes = springdoc_configuration(sha)
    exclude_patterns = [(pattern, ant_pattern_to_regex(pattern)) for pattern in excludes]
    operations, warnings = controller_operations(sha)

    def scanned(operation: ControllerOperation) -> bool:
        package = operation.controller.rsplit(".", 1)[0]
        return any(package == scan or package.startswith(scan + ".") for scan in packages)

    rows = []
    for operation in operations:
        excluded_by = next((pattern for pattern, regex in exclude_patterns if regex.match(operation.path)), None)
        reason = "hidden" if operation.hidden else (f"paths-to-exclude {excluded_by}" if excluded_by else None)
        rows.append({
            "method": operation.method,
            "path": operation.path,
            "raw_path": operation.raw_path,
            "controller": operation.controller.rsplit(".", 1)[-1],
            "handler": operation.handler,
            "excluded": reason,
            "scanned": scanned(operation),
            "in_spec": (operation.method, operation.path) in spec_ops,
        })

    controller_keys = {(row["method"], row["path"]) for row in rows}
    eligible = {(row["method"], row["path"]) for row in rows if not row["excluded"]}
    covered = eligible & spec_ops
    return {
        "script_version": SCRIPT_VERSION,
        "commit": meta[0],
        "date": meta[1],
        "author": meta[2],
        "subject": meta[3],
        "openapi": {
            "spec_path": spec_path,
            "packages_to_scan": packages,
            "paths_to_exclude": excludes,
            "spec_quiz_operations": len(spec_ops),
            "controller_operations": len(controller_keys),
            "eligible_operations": len(eligible),
            "covered_operations": len(covered),
            "coverage": round(len(covered) / len(eligible), 4) if eligible else None,
            "missing": sorted(f"{method} {path}" for method, path in eligible - spec_ops),
            "stale_in_spec": sorted(f"{method} {path}" for method, path in spec_ops - controller_keys),
            "operations": sorted(rows, key=lambda row: (row["path"], row["method"])),
            "warnings": warnings,
        },
        "client": client_metrics(sha, {normalize_path(path.removeprefix("/api/quiz")) for _, path in controller_keys}, quiz_schemas),
    }


def candidate_commit() -> str:
    return git("rev-parse", CANDIDATE).strip()


def timeline_commits() -> list[str]:
    commits = git("rev-list", "--first-parent", "--reverse", f"{RELATIONAL_BASELINE}..{candidate_commit()}", "--", *TIMELINE_PATHS).split()
    return [git("rev-parse", RELATIONAL_BASELINE).strip(), *commits]


def default_commits() -> list[str]:
    commits = [RELATIONAL_BASELINE, candidate_commit()]
    for commit in COMMIT_PAIRS:
        commits += [f"{commit}^", commit]
    return commits


def command_measure(arguments: argparse.Namespace) -> None:
    if shutil.which("scc") is None:
        sys.exit("scc is required (brew install scc)")
    out = Path(arguments.out) / "commits"
    out.mkdir(parents=True, exist_ok=True)
    commits = list(arguments.commits or default_commits())
    if arguments.timeline:
        commits += timeline_commits()
    seen = set()
    for commit in commits:
        sha = git("rev-parse", commit).strip()
        if sha in seen:
            continue
        seen.add(sha)
        target = out / f"{sha}.json"
        if target.exists() and not arguments.force and json.loads(target.read_text()).get("script_version") == SCRIPT_VERSION:
            continue
        result = measure_commit(sha)
        target.write_text(json.dumps(result, indent=2) + "\n")
        print(f"{sha[:11]} {result['date']} coverage={result['openapi']['coverage']} manual_quiz_calls={result['client']['manual_quiz_call_count']}", flush=True)


# ---------------------------------------------------------------------------------------------------------------------
# Report


def load_results(out: Path) -> dict[str, dict]:
    return {path.stem: json.loads(path.read_text()) for path in sorted((out / "commits").glob("*.json"))}


def summary_row(result: dict) -> dict:
    openapi, client = result["openapi"], result["client"]
    return {
        "date": result["date"],
        "commit": result["commit"][:11],
        "author": result["author"],
        "subject": result["subject"],
        "spec_quiz_operations": openapi["spec_quiz_operations"],
        "eligible_operations": openapi["eligible_operations"],
        "covered_operations": openapi["covered_operations"],
        "coverage": openapi["coverage"],
        "missing": len(openapi["missing"]),
        "stale_in_spec": len(openapi["stale_in_spec"]),
        "manual_quiz_calls": client["manual_quiz_call_count"],
        "http_code_files": client["http_code"]["file_count"],
        "http_code_loc": client["http_code"]["loc"],
        "wire_model_files": client["wire_models"]["file_count"],
        "wire_model_loc": client["wire_models"]["loc"],
        "mapping_functions": client["mapping_code"]["function_count"],
        "mapping_files": client["mapping_code"]["file_count"],
        "mapping_loc": client["mapping_code"]["loc"],
        "other_api_mapping_loc": client["other_api_mapping_code"]["loc"],
        "domain_model_files": client["domain_models"]["file_count"],
        "domain_model_loc": client["domain_models"]["loc"],
        "manual_integration_loc": client["manual_integration_loc"],
    }


def command_report(arguments: argparse.Namespace) -> None:
    out = Path(arguments.out)
    results = load_results(out)
    if not results:
        sys.exit(f"no measurements in {out / 'commits'}")
    # The report is labeled with the current script version, so every measurement must come from it; a stale file would mix two definitions.
    stale = sorted(f"{sha[:11]} ({result.get('script_version')})" for sha, result in results.items() if result.get("script_version") != SCRIPT_VERSION)
    if stale:
        sys.exit(f"{len(stale)} measurement(s) from another script version than {SCRIPT_VERSION}; run `measure --force` first: " + ", ".join(stale))
    timeline = [results[sha] for sha in (git("rev-parse", c).strip() for c in timeline_commits()) if sha in results]
    if timeline:
        with (out / "timeline.csv").open("w", newline="") as handle:
            writer = csv.DictWriter(handle, fieldnames=list(summary_row(timeline[0]).keys()))
            writer.writeheader()
            writer.writerows(summary_row(result) for result in timeline)

    def lookup(revision: str) -> dict | None:
        return results.get(git("rev-parse", revision).strip())

    columns = ["coverage", "covered_operations", "eligible_operations", "missing", "manual_quiz_calls", "http_code_loc", "wire_model_loc", "mapping_loc", "manual_integration_loc", "domain_model_loc"]

    def table(pairs: list[tuple[str, dict]]) -> list[str]:
        lines = ["| Commit | " + " | ".join(columns) + " |", "|---|" + "---|" * len(columns)]
        for label, result in pairs:
            row = summary_row(result)
            lines.append(f"| {label} | " + " | ".join(str(row[column]) for column in columns) + " |")
        return lines

    lines = ["# Track C summary", "", f"Script version `{SCRIPT_VERSION}`. Generated from `{out / 'commits'}`.", "", "## Headline", ""]
    baseline, head = lookup(RELATIONAL_BASELINE), lookup(candidate_commit())
    if baseline and head:
        lines += table([(f"baseline `{baseline['commit'][:11]}`", baseline), (f"candidate `{head['commit'][:11]}`", head)])
    lines += ["", "## Commit pairs", ""]
    for commit in COMMIT_PAIRS:
        parent, child = lookup(f"{commit}^"), lookup(commit)
        if parent and child:
            lines += [f"### `{child['commit'][:11]}` {child['subject']} ({child['author']})", ""]
            lines += table([("parent", parent), ("commit", child)]) + [""]
    if head:
        lines += [f"## Remaining items at the candidate `{head['commit'][:11]}`", "", "Missing OpenAPI operations:", ""]
        lines += [f"- `{item}`" for item in head["openapi"]["missing"]] or ["- none"]
        lines += ["", "Excluded operations:", ""]
        lines += [f"- `{row['method']} {row['raw_path']}` ({row['excluded']})" for row in head["openapi"]["operations"] if row["excluded"]] or ["- none"]
        lines += ["", "Stale operations in the spec (no controller method):", ""]
        lines += [f"- `{item}`" for item in head["openapi"]["stale_in_spec"]] or ["- none"]
        lines += ["", "Hand-written HTTP calls:", ""]
        lines += [f"- `{call['file']}:{call['line']}` {call['verb']} ({call['target']}): `{call['snippet']}`" for call in head["client"]["http_calls"]] or ["- none"]
        lines += ["", "Mapping code (functions):", ""]
        lines += [f"- `{function['file']}:{function['line']}` {function['name']} ({function['loc']} LOC"
                  + (", called by mapping code)" if function["called_by_mapping"] else ")") for function in head["client"]["mapping_code"]["functions"]] or ["- none"]
        lines += ["", "Parser warnings:", ""]
        lines += [f"- {warning}" for warning in head["openapi"]["warnings"]] or ["- none"]
    (out / "summary.md").write_text("\n".join(lines) + "\n")
    print(f"wrote {out / 'summary.md'}" + (f" and {out / 'timeline.csv'} ({len(timeline)} commits)" if timeline else ""))


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    subparsers = parser.add_subparsers(dest="command", required=True)
    measure = subparsers.add_parser("measure")
    measure.add_argument("--out", required=True)
    measure.add_argument("--commits", nargs="*")
    measure.add_argument("--timeline", action="store_true")
    measure.add_argument("--force", action="store_true")
    report = subparsers.add_parser("report")
    report.add_argument("--out", required=True)
    arguments = parser.parse_args()
    {"measure": command_measure, "report": command_report}[arguments.command](arguments)


if __name__ == "__main__":
    main()
