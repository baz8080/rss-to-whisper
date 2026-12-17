"""Refuse one-letter names, and comments that name a person and a date, on the lines a branch changes.

    python3 .house/style_check.py                 # against the merge-base with main
    python3 .house/style_check.py --base HEAD^1   # a PR's CI run: the merge's first parent
    python3 .house/style_check.py FILE ...        # only these files

Reads Python, JavaScript, TypeScript and Kotlin. Only lines the branch adds or changes are judged,
so existing code never fails it, and an untracked file counts whole. A shell script the branch
changes is run through shellcheck whole (practice.md, Shell scripts). Exits 0 clean, 1 with
findings, 2 when it could not look. A repo's extra allowed names and excluded paths come from
.house/lock.json, written from the house-style repo's list of repos. Copied here from the
house-style repo, which is where any change to it is made.
"""

import argparse
import ast
import io
import json
import os
import re
import shutil
import subprocess
import sys
import tokenize
from pathlib import Path

LOCK = Path(__file__).resolve().parent / "lock.json"
PYTHON = (".py",)
JAVASCRIPT = (".js", ".mjs", ".cjs", ".jsx", ".ts", ".mts", ".cts", ".tsx")
KOTLIN = (".kt", ".kts")
SUFFIXES = PYTHON + JAVASCRIPT + KOTLIN
# Third-party and generated code is never ours to rename or fix; Gradle writes gradlew.
EXCLUDED_PARTS = ("vendor", "node_modules", ".house", "gradlew")
EXCLUDED_SUFFIXES = (".min.js",)
_SHEBANG = re.compile(r"#!\s*/(?:usr/)?bin/(?:env\s+)?(?:ba|da)?sh\b")
# SC2329 calls a trap handler "never invoked" whenever the script's last line is an exit, in 0.11 and
# 0.12; try dropping this when house.yml's shellcheck pin moves.
SHELLCHECK = ("shellcheck", "--format=gcc", "--exclude=SC2329")
# general 1: `_` for a value nobody reads, and plane coordinates.
ALWAYS_ALLOWED = {"_", "x", "y", "z"}
LOOP_COUNTERS = {"i", "j", "k"}
# A `/` after one of these, or after `return`, starts a regex literal rather than a division.
REGEX_MAY_FOLLOW = "(,=:[!&|?{};+-*%<>~^"

_HUNK = re.compile(r"^@@ -\d+(?:,\d+)? \+(\d+)(?:,(\d+))? @@")
_DATE = r"(?:\d{4}-\d{2}-\d{2}|(?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)[a-z]* \d{4})"
_WHO = r"(?:@[A-Za-z][\w-]+|\b(?:by|per|from|asked|requested|said)\s+[A-Z][a-z]+)"
_PERSON_DATE = re.compile(rf"(?=.*{_DATE})(?=.*{_WHO})")
PERSON_DATE_MESSAGE = "comment names a person and a date; that belongs in the commit message"

_NAME = r"[A-Za-z_$][\w$]*"
_JS_DECLARATION = re.compile(r"\b(?:var|let|const)\s+([^;=]+?)\s*(?:=|;|$|\bof\b|\bin\b)")
_JS_FOR = re.compile(rf"\bfor\s*\(\s*(?:var|let|const)\s+({_NAME})")
# A classic `for (let n = 2; ...; n++)` header: its counter may be any letter, as the repos' own checks already allow.
_JS_CLASSIC_FOR = re.compile(rf"\bfor\s*\(\s*(?:var|let)\s+({_NAME})\s*=[^;]*;")
_JS_CATCH = re.compile(rf"\bcatch\s*\(\s*({_NAME})")
_JS_FUNCTION = re.compile(r"\bfunction\b\s*\*?\s*[\w$]*\s*\(([^)]*)\)")
_JS_ARROW_PARAMS = re.compile(rf"(?:\(([^()]*)\)|\b({_NAME}))\s*(?::\s*[^=]+?)?=>")
_KOTLIN_DECLARATION = re.compile(rf"\b(?:val|var)\s+({_NAME})")
_KOTLIN_DESTRUCTURE = re.compile(r"\b(?:val|var)\s+\(([^)]*)\)")
_KOTLIN_FOR = re.compile(r"\bfor\s*\(\s*\(?([^)]*?)\)?\s+in\b")
_KOTLIN_CATCH = re.compile(rf"\bcatch\s*\(\s*({_NAME})\s*:")
_KOTLIN_FUN = re.compile(r"\bfun\b[^(]*\(([^)]*)\)")
_KOTLIN_LAMBDA = re.compile(r"\{\s*([\w\s,:<>?]+?)\s*->")


class CannotLook(Exception):
    pass


def git(*args):
    result = subprocess.run(["git", *args], capture_output=True, text=True)
    if result.returncode != 0:
        raise CannotLook(f"git {' '.join(args)}: {result.stderr.strip()}")
    return result.stdout


def default_base():
    candidates = [ref for ref in ("main", "origin/main") if ref_exists(ref)]
    if not candidates:
        raise CannotLook("no main or origin/main to diff against; pass --base")
    newest = max(candidates, key=lambda ref: int(git("log", "-1", "--format=%ct", ref)))
    return git("merge-base", newest, "HEAD").strip()


def ref_exists(ref):
    try:
        git("rev-parse", "--verify", "-q", ref)
    except CannotLook:
        return False
    return True


def repo_settings():
    """The repo's extra allowed names and excluded path prefixes, from lock.json."""
    if not LOCK.exists():
        return set(), ()
    style = json.loads(LOCK.read_text()).get("style", {})
    return set(style.get("allow", [])), tuple(style.get("exclude", []))


def is_excluded(path, excludes):
    return any(part in EXCLUDED_PARTS for part in Path(path).parts) or any(
        path.startswith(prefix) for prefix in excludes
    )


def is_checked(path, excludes):
    return path.endswith(SUFFIXES) and not path.endswith(EXCLUDED_SUFFIXES) and not is_excluded(path, excludes)


def is_script(path, excludes):
    """A .sh file, or a file with no suffix that starts with an sh or bash shebang."""
    script = Path(path)
    if is_excluded(path, excludes) or not script.is_file():
        return False
    if script.suffix:
        return script.suffix == ".sh"
    with open(script, "rb") as file:
        first_line = file.readline().decode("utf-8", "replace")
    return bool(_SHEBANG.match(first_line))


def untracked(files):
    return git("ls-files", "--others", "--exclude-standard", "--", *files).splitlines()


def changed_lines(base, files, excludes):
    """{path: {line numbers added or changed}}, an untracked file counted whole."""
    diff = git("diff", "-U0", "--no-color", "--no-ext-diff", base, "--", *files)
    changed, path = {}, None
    for line in diff.splitlines():
        if line.startswith("+++ "):
            path = line[6:] if line.startswith("+++ b/") else None
        elif path and (hunk := _HUNK.match(line)):
            start, count = int(hunk.group(1)), int(hunk.group(2) or 1)
            changed.setdefault(path, set()).update(range(start, start + count))
    for path in untracked(files):
        if not is_checked(path, excludes):
            continue
        with open(path, encoding="utf-8") as file:
            changed[path] = set(range(1, sum(1 for _ in file) + 1))
    return {path: lines for path, lines in changed.items() if lines and is_checked(path, excludes)}


def changed_scripts(base, files, excludes):
    named = git("diff", "--name-only", "--diff-filter=d", "--no-ext-diff", base, "--", *files).splitlines()
    named += untracked(files)
    return sorted({path for path in named if is_script(path, excludes)})


def shell_findings(scripts):
    if not scripts:
        return []
    if shutil.which("shellcheck") is None:
        raise CannotLook(
            f"shellcheck is not installed, and these changed scripts need it: {', '.join(scripts)}."
            " Install it with apt install shellcheck, brew install shellcheck or pipx install shellcheck-py"
        )
    result = subprocess.run([*SHELLCHECK, *scripts], capture_output=True, text=True)
    if result.returncode not in (0, 1):
        raise CannotLook(f"shellcheck: {result.stderr.strip()}")
    return result.stdout.splitlines()


def refused(name, allowed, loop_variable=False):
    if len(name) != 1 or name in ALWAYS_ALLOWED or name in allowed:
        return False
    return not (loop_variable and name in LOOP_COUNTERS)


def python_findings(source, allowed):
    """[(line, message)] over the whole file; the caller keeps the changed lines."""
    try:
        tree = ast.parse(source)
    except SyntaxError as error:
        version = f"{sys.version_info.major}.{sys.version_info.minor}"
        raise CannotLook(f"Python {version} could not parse it (CI uses 3.14): {error}") from error
    one_liners, loop_targets = set(), set()
    for node in ast.walk(tree):
        if isinstance(node, ast.comprehension):
            one_liners.update(id(target) for target in ast.walk(node.target))
        elif isinstance(node, (ast.ListComp, ast.SetComp, ast.GeneratorExp, ast.DictComp)):
            one_liners.update(id(named.target) for named in ast.walk(node) if isinstance(named, ast.NamedExpr))
        elif isinstance(node, ast.Lambda):
            one_liners.update(id(argument) for argument in ast.walk(node.args))
        elif isinstance(node, (ast.For, ast.AsyncFor)):
            loop_targets.update(id(target) for target in ast.walk(node.target))
    found = []
    for node in ast.walk(tree):
        if id(node) in one_liners:
            continue
        if isinstance(node, ast.Name) and isinstance(node.ctx, ast.Store):
            if refused(node.id, allowed, loop_variable=id(node) in loop_targets):
                found.append((node.lineno, f"one-letter name `{node.id}`"))
        elif isinstance(node, ast.arg) and refused(node.arg, allowed):
            found.append((node.lineno, f"one-letter parameter `{node.arg}`"))
        elif isinstance(node, ast.ExceptHandler) and node.name and refused(node.name, allowed):
            found.append((node.lineno, f"one-letter error name `{node.name}`: call it `error`"))
    try:
        for token in tokenize.generate_tokens(io.StringIO(source).readline):
            if token.type == tokenize.COMMENT and _PERSON_DATE.search(token.string):
                found.append((token.start[0], PERSON_DATE_MESSAGE))
    except tokenize.TokenError as error:
        raise CannotLook(f"could not read the comments: {error}") from error
    return found


def mask(source, kotlin=False):
    """Each line's code with strings and comments blanked, and each line's comment text, as two lists."""
    # Both get every newline, so splitting them gives one entry per line in each.
    code, comments = [], []
    position, length = 0, len(source)
    regex_may_start = True
    while position < length:
        char = source[position]
        if char == "\n":
            code.append(char)
            comments.append(char)
            position += 1
            regex_may_start = True
            continue
        if source.startswith("//", position):
            end = source.find("\n", position)
            end = length if end == -1 else end
            comments.append(source[position + 2 : end])
            position = end
            continue
        if source.startswith("/*", position):
            end = source.find("*/", position + 2)
            end = length if end == -1 else end + 2
            comments.append(source[position:end])
            code.append("\n" * source.count("\n", position, end))
            position = end
            continue
        quote = '"""' if kotlin and source.startswith('"""', position) else char
        is_regex = not kotlin and char == "/" and regex_may_start
        if quote in ('"""', '"', "'", "`") or is_regex:
            end = string_end(source, position, "/" if is_regex else quote)
            newlines = source.count("\n", position, end)
            code.append('""' + "\n" * newlines)
            comments.append("\n" * newlines)
            position = end
            regex_may_start = False
            continue
        code.append(char)
        if not char.isspace():
            regex_may_start = char in REGEX_MAY_FOLLOW or source.endswith("return", 0, position + 1)
        position += 1
    return "".join(code).split("\n"), "".join(comments).split("\n")


def string_end(source, start, quote):
    """The index just past a string, template or regex literal that opens at start."""
    position = start + len(quote)
    in_class = False
    while position < len(source):
        if source[position] == "\\":
            position += 2
            continue
        if quote != "`" and quote != '"""' and source[position] == "\n":
            return position
        if quote == "/" and source[position] == "[":
            in_class = True
        elif quote == "/" and source[position] == "]":
            in_class = False
        elif source.startswith(quote, position) and not in_class:
            return position + len(quote)
        position += 1
    return position


def block_stays_open(code_line, opening):
    """Whether the `{` at opening is still open at the end of the line."""
    depth = 0
    for char in code_line[opening:]:
        depth += char == "{"
        depth -= char == "}"
        if depth == 0:
            return False
    return True


def arrow_is_long(code_line, end):
    """An arrow whose body opens a `{` block left open on this line. An expression body is one line."""
    rest = code_line[end:]
    stripped = rest.lstrip()
    return stripped.startswith("{") and block_stays_open(code_line, end + len(rest) - len(stripped))


def function_is_long(code_line, end):
    opening = code_line.find("{", end)
    return opening == -1 or block_stays_open(code_line, opening)


def parameter_names(text):
    """`a, b = 1, {c}, ...d: T` gives a, b and d; destructured patterns are left to the reader."""
    names, depth, current = [], 0, []
    for char in text + ",":
        if char in "([{<":
            depth += 1
        elif char in ")]}>":
            depth -= 1
        if char == "," and depth == 0:
            names.append("".join(current))
            current = []
        else:
            current.append(char)
    simple = []
    for name in names:
        bare = name.strip().lstrip(".").split("=")[0].split(":")[0].strip().rstrip("?")
        if re.fullmatch(_NAME, bare):
            simple.append(bare)
    return simple


def javascript_line_findings(line, allowed):
    found = []
    loop_names = {match.group(1) for match in _JS_FOR.finditer(line)}
    counters = {match.group(1) for match in _JS_CLASSIC_FOR.finditer(line)}
    for match in _JS_DECLARATION.finditer(line):
        mutable = not match.group(0).startswith("const")
        for name in parameter_names(match.group(1)):
            if name in counters:
                continue
            if refused(name, allowed, loop_variable=mutable or name in loop_names):
                found.append(f"one-letter name `{name}`")
    for match in _JS_CATCH.finditer(line):
        if refused(match.group(1), allowed):
            found.append(f"one-letter error name `{match.group(1)}`: call it `err` or `error`")
    callables = [(match.group(1), function_is_long(line, match.end())) for match in _JS_FUNCTION.finditer(line)]
    callables += [
        (match.group(2) if match.group(1) is None else match.group(1), arrow_is_long(line, match.end()))
        for match in _JS_ARROW_PARAMS.finditer(line)
    ]
    for parameters, is_long in callables:
        if not is_long:
            continue
        for name in parameter_names(parameters):
            if refused(name, allowed):
                found.append(f"one-letter parameter `{name}` in a function longer than a line")
    return found


def kotlin_line_findings(line, allowed):
    found = []
    for match in _KOTLIN_FOR.finditer(line):
        for name in parameter_names(match.group(1)):
            if refused(name, allowed, loop_variable=True):
                found.append(f"one-letter loop variable `{name}`")
    for match in _KOTLIN_DECLARATION.finditer(line):
        counter = match.group(0).startswith("var")
        if refused(match.group(1), allowed, loop_variable=counter):
            found.append(f"one-letter name `{match.group(1)}`")
    for match in _KOTLIN_DESTRUCTURE.finditer(line):
        for name in parameter_names(match.group(1)):
            if refused(name, allowed):
                found.append(f"one-letter name `{name}`")
    for match in _KOTLIN_CATCH.finditer(line):
        if refused(match.group(1), allowed):
            found.append(f"one-letter error name `{match.group(1)}`: call it `error`")
    for match in _KOTLIN_FUN.finditer(line):
        for name in parameter_names(match.group(1)):
            if refused(name, allowed):
                found.append(f"one-letter parameter `{name}`")
    for match in _KOTLIN_LAMBDA.finditer(line):
        if not block_stays_open(line, match.start()):
            continue
        for name in parameter_names(match.group(1)):
            if refused(name, allowed):
                found.append(f"one-letter parameter `{name}` in a lambda longer than a line")
    return found


def braced_findings(source, allowed, kotlin):
    code, comments = mask(source, kotlin=kotlin)
    line_findings = kotlin_line_findings if kotlin else javascript_line_findings
    found = []
    for number, line in enumerate(code, 1):
        comment = comments[number - 1]
        found += [(number, message) for message in line_findings(line, allowed)]
        if comment and _PERSON_DATE.search(comment):
            found.append((number, PERSON_DATE_MESSAGE))
    return found


def findings_for(path, source, allowed):
    if path.endswith(PYTHON):
        return python_findings(source, allowed)
    return braced_findings(source, allowed, kotlin=path.endswith(KOTLIN))


def check(changed, allowed):
    report = []
    for path, lines in sorted(changed.items()):
        source = Path(path).read_text(encoding="utf-8")
        found = findings_for(path, source, allowed)
        report += [f"{path}:{line}: {message}" for line, message in sorted(set(found)) if line in lines]
    return report


def main(argv):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument(
        "--base", help="rev to diff against (default: the merge-base with the newer of main and origin/main)"
    )
    parser.add_argument("files", nargs="*", help="limit the check to these files")
    args = parser.parse_args(argv)
    try:
        # git diff names files from the top of the repo, so read them from there too.
        top = os.path.realpath(git("rev-parse", "--show-toplevel").strip())
        files = [os.path.relpath(os.path.realpath(path), top) for path in args.files]
        os.chdir(top)
        allowed, excludes = repo_settings()
        base = args.base or default_base()
        report = check(changed_lines(base, files, excludes), allowed)
        report += shell_findings(changed_scripts(base, files, excludes))
    except CannotLook as error:
        print(f"style check could not look: {error}", file=sys.stderr)
        return 2
    except Exception as error:
        # Exit 1 means findings, so anything unforeseen (a broken lock.json, a file too deep for ast) is a 2.
        print(f"style check could not look: {error!r}", file=sys.stderr)
        return 2
    if report:
        print("\n".join(report), file=sys.stderr)
        print(
            "\nThe house rules (.house/style/general.md, rule 1 and Comments) refuse these on changed lines,"
            " and practice.md (Shell scripts) asks a changed script to pass shellcheck."
            " A name the repo allows on purpose goes in the house-style repo's list, with the reason.",
            file=sys.stderr,
        )
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
