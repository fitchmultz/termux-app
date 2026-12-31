#!/usr/bin/env python3
"""Check literal Actions pins and inline shell heredocs alongside actionlint."""

import os
import re
import shlex
import subprocess
import sys
from collections import deque
from collections.abc import Iterator, Sequence
from pathlib import Path

MAX_HEREDOC_LINES = 15
ACTION_PIN = re.compile(r"[\w.-]+/[\w.-]+(?:/[\w./-]+)?@[0-9a-fA-F]{40}", re.ASCII)
IMAGE_PIN = re.compile(r"[^@\s]+@sha256:[0-9a-fA-F]{64}")

YAML_QUOTED = r"""(?:"(?:[^"\\]|\\.)*"|'(?:[^']|'')*')"""
YAML_EXPRESSION = r"\$\{\{.*?\}\}"
YAML_KEY = r"""(?:[\w.-]+|'[\w.-]+'|"[\w.-]+")"""
YAML_MAPPING = re.compile(
    rf"^(?P<indent> *(?:- +)?)(?P<key>{YAML_KEY})\s*:(?=\s|$)\s*(?P<value>.*)"
)
YAML_COMMENT = re.compile(rf"{YAML_QUOTED}|{YAML_EXPRESSION}|(?P<comment>(?<!\S)#.*)")
YAML_FLOW_FIELD = re.compile(
    rf"{YAML_QUOTED}|{YAML_EXPRESSION}|"
    rf"[{{,]\s*(?P<key>{YAML_KEY})\s*:\s*"
    rf"(?P<value>{YAML_QUOTED}|{YAML_EXPRESSION}|[^{{}}\[\],]*)"
)
YAML_FLOW_BOUNDARY = re.compile(rf"{YAML_QUOTED}|{YAML_EXPRESSION}|([{{}}\[\]])")
YAML_ANCHOR = re.compile(r"&([\w.-]+)(?:[ \t]+(.*))?$")
YAML_BLOCK = re.compile(r"[|>](?:[1-9][+-]?|[+-][1-9]?)?")

# Match shell tokens only outside quoted strings and arithmetic expressions.
# Heredoc delimiters can combine quoted, escaped, and unquoted word segments.
SHELL_TOKEN = re.compile(r"""\$\(\(|\$\(|\(\(|<<<|<<|\\.|\$?'|["`#()]|\\$""")
SHELL_SHEBANG = re.compile(
    rb"^\s*(?:/usr/bin/env\s+(?:-S\s+)?)?(?:[^\s]*/)?(?:sh|bash|dash)(?:\s|$)"
)
DELIMITER = re.compile(
    r"""(-?)[ \t]*('(?:[^']*)'|"(?:[^"\\]|\\.)*"|\\.|[^ \t'"\\<>&;|()])+"""
)


def without_yaml_comment(line: str) -> str:
    for match in YAML_COMMENT.finditer(line):
        if match.group("comment") is not None:
            return line[: match.start()]
    return line


def flow_balance(line: str) -> int:
    balance = 0
    for match in YAML_FLOW_BOUNDARY.finditer(line):
        boundary = match.group(1)
        if boundary in {"{", "["}:
            balance += 1
        elif boundary in {"}", "]"}:
            balance -= 1
    return balance


def yaml_fields(lines: Sequence[str]) -> Iterator[tuple[int, str, str, list[str]]]:
    """Yield workflow mapping fields and de-indented literal scalar bodies."""
    index = 0
    while index < len(lines):
        line = without_yaml_comment(lines[index])
        index += 1
        number = index
        mapping = YAML_MAPPING.match(line)
        scalar = line.strip().removeprefix("- ").lstrip()
        if mapping is not None:
            key = str(mapping.group("key")).strip("\"'")
            value = str(mapping.group("value")).rstrip()
            anchor = YAML_ANCHOR.fullmatch(value)
            scalar = (anchor.group(2) or "") if anchor else value
            block: list[str] = []
            if YAML_BLOCK.fullmatch(scalar):
                indent = len(mapping.group("indent"))
                while index < len(lines):
                    body = lines[index]
                    if body.strip() and len(body) - len(body.lstrip(" ")) <= indent:
                        break
                    block.append(body)
                    index += 1
                width = next(
                    (
                        len(body) - len(body.lstrip(" "))
                        for body in block
                        if body.strip()
                    ),
                    0,
                )
                block = [body[width:] for body in block]
            yield number, key, value, block
        if scalar.startswith(("{", "[")):
            chunks = [scalar]
            balance = flow_balance(scalar)
            while balance > 0 and index < len(lines):
                chunk = without_yaml_comment(lines[index])
                chunks.append(chunk)
                balance += flow_balance(chunk)
                index += 1
            yield from yaml_flow_fields(number, "\n".join(chunks))


def yaml_flow_fields(
    number: int, value: str
) -> Iterator[tuple[int, str, str, list[str]]]:
    for field in YAML_FLOW_FIELD.finditer(value):
        key = field.group("key")
        if key is not None:
            line = number + value.count("\n", 0, field.start("key"))
            yield line, str(key).strip("\"'"), str(field.group("value")).strip(), []


def pin_error(key: str, value: str) -> str:
    if key == "uses" and not (
        (value.startswith("./") and len(value) > 2) or ACTION_PIN.fullmatch(value)
    ):
        return f"pin action {value!r} to a full 40-hex commit SHA"
    if key in {"container", "image"} and not IMAGE_PIN.fullmatch(value):
        return f"pin {key} image {value!r} to an @sha256:<64-hex> digest"
    return ""


def heredoc_headers(
    line: str, contexts: list[str]
) -> tuple[list[tuple[str, bool]], bool]:
    """Find shell redirections, excluding comments, literals, shifts, and here-strings."""
    headers: list[tuple[str, bool]] = []
    offset = 0
    while (match := SHELL_TOKEN.search(line, offset)) is not None:
        part = match.group()
        offset = match.end()
        context = contexts[-1]
        if context == "'":
            # A backslash is literal inside an ordinary single-quoted string.
            if part.endswith("'"):
                contexts.pop()
            continue
        if part == "\\":
            return headers, True
        if part.startswith("\\"):
            continue
        if context == "$'":
            if part == "'":
                contexts.pop()
            continue
        if context == "arithmetic":
            if part == "(":
                contexts.append("arithmetic")
            elif part in {"$((", "(("}:
                contexts.extend(("arithmetic", "arithmetic"))
            elif part == ")":
                contexts.pop()
            continue
        if part == context and part in {'"', "`", ")"}:
            contexts.pop()
        elif part == "$((" or (part == "((" and context != '"'):
            contexts.extend(("arithmetic", "arithmetic"))
        elif part in {"$(", "`"}:
            contexts.append(")" if part == "$(" else "`")
        elif context != '"':
            if part in {"'", "$'", '"', "("}:
                contexts.append(")" if part == "(" else part)
            elif part == "#" and (
                match.start() == 0 or line[match.start() - 1] in " \t;&|()<>"
            ):
                break
            elif (
                part == "<<"
                and (delimiter := DELIMITER.match(line, offset)) is not None
            ):
                tab_marker = delimiter.group(1)
                raw_word = delimiter.group()[len(tab_marker) :].lstrip()
                words = shlex.split(raw_word)
                if words:
                    headers.append((words[0], tab_marker == "-"))
                offset = delimiter.end()
    return headers, False


def heredoc_errors(lines: Sequence[str], start: int = 1) -> Iterator[tuple[int, str]]:
    contexts = [""]
    pending: deque[tuple[str, bool, int]] = deque()
    body = start
    continued = False
    for number, line in enumerate(lines, start):
        if pending and not continued:
            delimiter, strip_tabs, header = pending[0]
            candidate = line.lstrip("\t") if strip_tabs else line
            if candidate == delimiter:
                pending.popleft()
                if number - body > MAX_HEREDOC_LINES:
                    yield (
                        header,
                        (
                            f"heredoc {delimiter!r} has {number - body} body lines "
                            f"(max {MAX_HEREDOC_LINES}); extract it to a linted file"
                        ),
                    )
                body = number + 1
        else:
            headers, continued = heredoc_headers(line, contexts)
            pending.extend((word, tabs, number) for word, tabs in headers)
            body = number + 1
    for word, _, header in pending:
        yield header, f"heredoc {word!r} has no closing delimiter"


def yaml_errors(lines: Sequence[str]) -> Iterator[tuple[int, str]]:
    anchors: dict[str, str] = {}
    for number, key, value, block in yaml_fields(lines):
        anchor = YAML_ANCHOR.fullmatch(value)
        if anchor:
            value = anchor[2] or ""
        if block:
            if key == "run":
                yield from heredoc_errors(block, number + 1)
            value = " ".join(line.strip() for line in block).strip()
        if value.startswith("*"):
            value = anchors.get(value[1:], value)
        if anchor:
            anchors[anchor[1]] = value
        if key not in {"uses", "container", "image"} or (
            key == "container" and (not value or value.startswith("{"))
        ):
            continue
        if error := pin_error(key, value.strip("\"'")):
            yield number, error


def worktree_paths(root: Path) -> Iterator[Path]:
    paths = subprocess.check_output(
        [
            "git",
            "ls-files",
            "-z",
            "--cached",
            "--others",
            "--exclude-standard",
            "--deduplicate",
        ],
        cwd=root,
    )
    return (Path(os.fsdecode(path)) for path in paths.split(b"\0") if path)


def source_errors(root: Path, path: Path) -> Iterator[tuple[int, str]]:
    is_yaml = path.suffix in {".yaml", ".yml"} and (
        path.parent == Path(".github/workflows")
        or (path.stem == "action" and path.is_relative_to(".github/actions"))
    )
    is_shell = path.suffix in {".sh", ".bash"}
    if not (is_yaml or is_shell) and path.suffix:
        return
    source = root / path
    if not source.is_file(follow_symlinks=False) or any(
        (root / parent).is_symlink() for parent in path.parents
    ):
        return
    try:
        with source.open("rb") as stream:
            if not (is_yaml or is_shell):
                if stream.read(2) != b"#!" or not SHELL_SHEBANG.match(
                    stream.readline()
                ):
                    return
                stream.seek(0)
            lines = stream.read().decode("utf-8").splitlines()
    except FileNotFoundError, IsADirectoryError:
        # A cached path can be deleted or replaced by a directory in the worktree.
        return
    yield from yaml_errors(lines) if is_yaml else heredoc_errors(lines)


def main() -> int:
    root = Path(__file__).resolve().parents[2]
    failed = False
    try:
        for path in worktree_paths(root):
            for number, error in source_errors(root, path):
                sys.stderr.write(f"{path}:{number}: {error}\n")
                failed = True
    except (OSError, UnicodeError, subprocess.CalledProcessError) as error:
        sys.stderr.write(f"Cannot check Actions pins and heredocs: {error}\n")
        return 1
    return int(failed)


if __name__ == "__main__":
    raise SystemExit(main())
