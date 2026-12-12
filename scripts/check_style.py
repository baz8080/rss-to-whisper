#!/usr/bin/env python3
"""Refuse docs/code-style.md breaks on the lines a branch adds or changes.

Exit 0 when clean, 1 with findings, 2 when it could not look.
"""

import argparse
import ast
import io
import os
import re
import subprocess
import sys
import tokenize
from dataclasses import dataclass

CHECKED_SUFFIXES = (".kt", ".kts", ".py")
COUNTERS = {"i", "j", "k"}
ALLOWED_CATCH_NAMES = {"e"}

DATE = re.compile(
    r"\b(19|20)\d\d-\d\d-\d\d\b"
    r"|\b(Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Sept|Oct|Nov|Dec)[a-z]*\.? \d{1,2}(st|nd|rd|th)?,? (19|20)\d\d\b"
    r"|\b\d{1,2} (Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Sept|Oct|Nov|Dec)[a-z]* (19|20)\d\d\b"
)
TICKET = re.compile(r"(?<![\w&])#\d+\b|\b(PR|issue|pull request)\s*#?\d+\b", re.IGNORECASE)
KDOC_TAGS = "param|return|returns|throws|exception|see|property|constructor|receiver|sample|suppress|since|author"
MENTION = re.compile(rf"(?<![\w.])@(?!(?:{KDOC_TAGS})\b)[a-z][\w-]*\b")


@dataclass(frozen=True)
class Finding:
    path: str
    line: int
    message: str

    def __str__(self):
        return f"{self.path}:{self.line}: {self.message}"


class CannotLook(Exception):
    pass


@dataclass
class MaskedSource:
    """Each line with string contents blanked and comments removed, and each line's comment text apart."""

    code: list
    comments: list


def mask_kotlin(text):
    code = []
    comments = []
    line_code = []
    line_comment = []
    position = 0
    block_depth = 0
    # Stack of open string kinds ('"' or '"""') and template braces ('{').
    stack = []

    def end_line():
        code.append("".join(line_code))
        comments.append("".join(line_comment))
        line_code.clear()
        line_comment.clear()

    while position < len(text):
        char = text[position]
        rest = text[position : position + 3]
        if char == "\n":
            end_line()
            position += 1
            continue
        if block_depth:
            if text.startswith("*/", position):
                block_depth -= 1
                position += 2
            elif text.startswith("/*", position):
                block_depth += 1
                position += 2
            else:
                line_comment.append(char)
                position += 1
            continue
        in_string = stack and stack[-1] != "{"
        if in_string:
            kind = stack[-1]
            if kind == '"' and char == "\\":
                line_code.append("  ")
                position += 2
            elif text.startswith(kind, position) and not (kind == '"""' and text.startswith('""""', position)):
                line_code.append(kind)
                stack.pop()
                position += len(kind)
            elif text.startswith("${", position):
                line_code.append(" {")
                stack.append("{")
                position += 2
            else:
                line_code.append(" ")
                position += 1
            continue
        if text.startswith("//", position):
            end = text.find("\n", position)
            end = len(text) if end == -1 else end
            line_comment.append(text[position + 2 : end])
            position = end
            continue
        if text.startswith("/*", position):
            block_depth = 1
            position += 2
            continue
        if rest == '"""':
            line_code.append('"""')
            stack.append('"""')
            position += 3
            continue
        if char == '"':
            line_code.append('"')
            stack.append('"')
            position += 1
            continue
        if char == "'":
            match = re.match(r"'(\\u[0-9a-fA-F]{4}|\\.|[^'\\])'", text[position:])
            if match:
                line_code.append("' '".ljust(len(match.group(0))))
                position += len(match.group(0))
                continue
        if char == "{" and stack:
            stack.append("{")
        elif char == "}" and stack and stack[-1] == "{":
            stack.pop()
        line_code.append(char)
        position += 1
    end_line()
    return MaskedSource(code, comments)


def mask_python(text):
    lines = text.split("\n")
    code = [list(line) for line in lines]
    comments = [""] * len(lines)
    try:
        tokens = list(tokenize.generate_tokens(io.StringIO(text).readline))
    except (tokenize.TokenError, SyntaxError, IndentationError) as error:
        raise CannotLook(f"could not tokenize: {error}") from error
    for token in tokens:
        (start_row, start_col), (end_row, end_col) = token.start, token.end
        if token.type == tokenize.COMMENT:
            comments[start_row - 1] = token.string[1:]
            code[start_row - 1][start_col:end_col] = [" "] * (end_col - start_col)
        elif token.type in (tokenize.STRING, getattr(tokenize, "FSTRING_MIDDLE", -1)):
            for row in range(start_row, end_row + 1):
                line = code[row - 1]
                first = start_col if row == start_row else 0
                last = end_col if row == end_row else len(line)
                for column in range(first, last):
                    if line[column] not in "\"'":
                        line[column] = " "
    return MaskedSource(["".join(line) for line in code], comments)


ONE_LETTER = r"([a-z])"

KOTLIN_RULES = [
    ("val/var", re.compile(r"\b(?:val|var)\s+" + ONE_LETTER + r"\b(?!\s*\.)")),
    ("for", re.compile(r"\bfor\s*\(\s*" + ONE_LETTER + r"\s+in\b")),
    ("catch", re.compile(r"\bcatch\s*\(\s*" + ONE_LETTER + r"\s*:")),
    (
        "parameter",
        re.compile(r"(?:\bfun\b[^(]*\(|,)\s*(?:(?:vararg|noinline|crossinline)\s+)?" + ONE_LETTER + r"\s*:\s*[\w(@]"),
    ),
    (
        "parameter",
        re.compile(
            r"^\s*(?:(?:private|internal|protected|public|override|val|var|vararg)\s+)*" + ONE_LETTER + r"\s*:\s*[\w(@]"
        ),
    ),
]
KOTLIN_DESTRUCTURE = re.compile(r"\b(?:val|var)\s*\(([^)]*)\)|\bfor\s*\(\s*\(([^)]*)\)\s+in\b")
KOTLIN_LAMBDA = re.compile(r"\{\s*\(?\s*([\w\s,_]+?)\s*\)?\s*->")


def closes_on_line(code_line, brace):
    depth = 0
    for char in code_line[brace:]:
        if char == "{":
            depth += 1
        elif char == "}":
            depth -= 1
            if depth == 0:
                return True
    return False


def kotlin_name_findings(code_line):
    found = []
    for kind, pattern in KOTLIN_RULES:
        for match in pattern.finditer(code_line):
            found.append((kind, match.group(1)))
    for match in KOTLIN_DESTRUCTURE.finditer(code_line):
        names = match.group(1) if match.group(1) is not None else match.group(2)
        for name in names.split(","):
            name = name.strip().split(":")[0].strip()
            if re.fullmatch(r"[a-z]", name):
                found.append(("destructuring", name))
    for match in KOTLIN_LAMBDA.finditer(code_line):
        if closes_on_line(code_line, match.start()):
            continue
        for name in match.group(1).split(","):
            name = name.strip()
            if re.fullmatch(r"[a-z]", name):
                found.append(("multi-line lambda parameter", name))
    kept = {}
    for kind, name in found:
        allowed = (
            (kind == "catch" and name in ALLOWED_CATCH_NAMES)
            or (kind == "for" and name in COUNTERS)
            or (kind == "val/var" and name in COUNTERS and "var " in code_line)
        )
        if not allowed:
            kept.setdefault(name, kind)
    return [(kind, name) for name, kind in kept.items()]


def python_name_findings(text):
    """Every one-letter name a Python file binds, by line, leaving comprehensions and lambdas alone."""
    try:
        tree = ast.parse(text)
    except SyntaxError as error:
        raise CannotLook(f"could not parse: {error}") from error
    one_liners = set()
    loop_targets = set()
    for node in ast.walk(tree):
        if isinstance(node, ast.Lambda):
            one_liners.update(id(argument) for argument in ast.walk(node.args))
        elif isinstance(node, ast.comprehension):
            one_liners.update(id(target) for target in ast.walk(node.target))
        elif isinstance(node, (ast.For, ast.AsyncFor)):
            loop_targets.update(id(target) for target in ast.walk(node.target))
    by_line = {}

    def add(line, kind, name):
        if re.fullmatch(r"[a-z]", name or ""):
            by_line.setdefault(line, []).append((kind, name))

    for node in ast.walk(tree):
        if id(node) in one_liners:
            continue
        if isinstance(node, ast.arg):
            add(node.lineno, "parameter", node.arg)
        elif isinstance(node, ast.ExceptHandler) and node.name not in ALLOWED_CATCH_NAMES:
            add(node.lineno, "except", node.name)
        elif isinstance(node, (ast.For, ast.AsyncFor)):
            for target in ast.walk(node.target):
                if isinstance(target, ast.Name) and target.id not in COUNTERS:
                    add(target.lineno, "for", target.id)
        elif isinstance(node, ast.Name) and isinstance(node.ctx, ast.Store) and id(node) not in loop_targets:
            add(node.lineno, "assignment", node.id)
    return by_line


def comment_findings(comment, author_names):
    if not comment.strip():
        return []
    found = []
    if TICKET.search(comment):
        found.append("comment names an issue or PR number: put it in the commit message")
    if DATE.search(comment) and (
        MENTION.search(comment) or any(re.search(rf"\b{re.escape(name)}\b", comment) for name in author_names)
    ):
        found.append("comment names a person and a date: who and when go in the commit message")
    return found


def findings_for_file(path, text, changed_lines, author_names):
    if path.endswith(".py"):
        masked = mask_python(text)
        python_names = python_name_findings(text)

        def names_on(number):
            return python_names.get(number, [])
    else:
        masked = mask_kotlin(text)

        def names_on(number):
            return kotlin_name_findings(masked.code[number - 1])

    findings = []
    for number in sorted(changed_lines):
        if number < 1 or number > len(masked.code):
            continue
        for kind, name in names_on(number):
            findings.append(Finding(path, number, f"one-letter name '{name}' ({kind}): name it for what it is"))
        for message in comment_findings(masked.comments[number - 1], author_names):
            findings.append(Finding(path, number, message))
    return findings


def git(*args):
    result = subprocess.run(["git", "-c", "core.quotePath=false", *args], capture_output=True, text=True)
    if result.returncode != 0:
        raise CannotLook(f"git {' '.join(args)}: {result.stderr.strip()}")
    return result.stdout


def default_base():
    if os.environ.get("GITHUB_EVENT_NAME") == "pull_request":
        return git("rev-parse", "HEAD^1").strip()
    candidates = []
    for ref in ("main", "origin/main"):
        try:
            timestamp = int(git("log", "-1", "--format=%ct", ref).strip())
        except (CannotLook, ValueError):
            continue
        candidates.append((timestamp, ref))
    if not candidates:
        raise CannotLook("neither main nor origin/main exists: pass --base")
    newest = max(candidates)[1]
    return git("merge-base", "HEAD", newest).strip()


HUNK = re.compile(r"^@@ -\d+(?:,\d+)? \+(\d+)(?:,(\d+))? @@")


def parse_diff(diff_text):
    changed = {}
    current = None
    previous = ""
    for line in diff_text.split("\n"):
        after_old_name, previous = previous.startswith("--- "), line
        if after_old_name and line.startswith("+++ "):
            target = line[4:]
            current = target[2:] if target.startswith("b/") else None
            if current is not None:
                changed.setdefault(current, set())
            continue
        match = HUNK.match(line)
        if match and current is not None:
            start = int(match.group(1))
            count = int(match.group(2)) if match.group(2) is not None else 1
            changed[current].update(range(start, start + count))
    return changed


def changed_lines(base, paths):
    pathspecs = [f"*{suffix}" for suffix in CHECKED_SUFFIXES]
    diff = git("diff", "-U0", "--no-color", "--no-ext-diff", base, "--", *pathspecs)
    changed = parse_diff(diff)
    for path in git("ls-files", "--others", "--exclude-standard", "--", *pathspecs).split("\n"):
        if path:
            with open(path, encoding="utf-8") as file:
                changed[path] = set(range(1, file.read().count("\n") + 2))
    if paths:
        root = git("rev-parse", "--show-toplevel").strip()
        wanted = {os.path.relpath(os.path.abspath(path), root) for path in paths}
        changed = {path: lines for path, lines in changed.items() if path in wanted}
    return changed


def author_names():
    names = set()
    for author in git("log", "--format=%an").split("\n"):
        for part in author.split():
            if len(part) > 2 and part[0].isupper() and part not in {"Claude", "GitHub"}:
                names.add(part)
    return names


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", help="the commit to compare against (default: the branch's merge-base with main)")
    parser.add_argument("paths", nargs="*", help="only check these files")
    args = parser.parse_args(argv)
    try:
        root = git("rev-parse", "--show-toplevel").strip()
        os.chdir(root)
        base = args.base or default_base()
        changes = changed_lines(base, args.paths)
        names = author_names()
        findings = []
        for path, lines in sorted(changes.items()):
            if not lines or not path.endswith(CHECKED_SUFFIXES) or not os.path.exists(path):
                continue
            with open(path, encoding="utf-8") as file:
                findings += findings_for_file(path, file.read(), lines, names)
    except (CannotLook, OSError) as error:
        print(f"check_style: could not look: {error}", file=sys.stderr)
        return 2
    for finding in findings:
        print(finding)
    if findings:
        print(f"{len(findings)} style finding(s); see docs/code-style.md", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
