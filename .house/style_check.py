"""Refuse short and ruled-out names, long HTML lines in scripts, and comments that say who, when or which issue.

    python3 .house/style_check.py                 # against the merge-base with main
    python3 .house/style_check.py --base HEAD^1   # a PR's CI run: the merge's first parent
    python3 .house/style_check.py FILE ...        # only these files

Reads Python, JavaScript, TypeScript, Kotlin, a page's inline scripts, and the comments in HTML and
CSS. Only lines the branch adds or changes are judged, so existing code never fails it, and an
untracked file counts whole. In a repo that refuses dashes, every text file is read for them. A
shell script the branch changes is run through shellcheck whole (practice.md, Shell scripts). A long
comment or docstring, or two hyphens used as a dash in a comment, gets a note. A note is printed. It
counts as a finding only when the check is run on named files, which is how the edit hook runs it.
Exits 0 clean, 1 with findings, 2 when it could not look. A repo's
extra allowed names, excluded paths and dash rule come from .house/lock.json, written from the
house-style repo's list of repos. Copied here from the house-style repo, which is where any change
to it is made.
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
from typing import NamedTuple

LOCK = Path(__file__).resolve().parent / "lock.json"
PYTHON = (".py",)
JAVASCRIPT = (".js", ".mjs", ".cjs", ".jsx", ".ts", ".mts", ".cts", ".tsx")
KOTLIN = (".kt", ".kts")
HTML = (".html",)
CSS = (".css",)
SUFFIXES = PYTHON + JAVASCRIPT + KOTLIN + HTML + CSS
# We don't fix third-party or generated code, and fixtures stay as recorded.
# Gradle writes gradlew.
EXCLUDED_PARTS = ("vendor", "node_modules", ".house", "gradlew", "fixtures")
EXCLUDED_SUFFIXES = (".min.js", ".min.css")
TEST_FOLDERS = ("test", "tests", "__tests__")
_SHEBANG = re.compile(r"#!\s*/(?:usr/)?bin/(?:env\s+)?(?:ba|da)?sh\b")
# SC2329 calls a trap handler "never invoked" whenever the script's last line is an exit, in 0.11 and
# 0.12; try dropping this when house.yml's shellcheck pin moves.
SHELLCHECK = ("shellcheck", "--format=gcc", "--exclude=SC2329")
# general 1: `_` for a value nobody reads, and plane coordinates.
ALWAYS_ALLOWED = {"_", "x", "y", "z"}
LOOP_COUNTERS = {"i", "j", "k"}
# general 1: two-letter names that are real words, or that mean something as a pair. Any other is a code.
TWO_LETTER_WORDS = set(
    "ad ai am as at be by db do el en eu fs ga go hi hr id if in io ip is it js km li lo mb md me mm ms my ni no of"
    " ok ol on or os ox pi pm px py re so td th to tr ts tz ui uk ul up us vs we xs ys".split()
)
_NUMBERED = re.compile(r"[a-z]\d")
# The words in `didNotGo`, `did_not_go` and `HTMLParser`.
_NAME_WORD = re.compile(r"[A-Z]+(?![a-z])|[A-Z]?[a-z]+|\d+")
# The usual name for the page or handler that answers a 404.
NOT_FOUND = ["not", "found"]
_COORDINATE = re.compile(r"\b[a-z][xy]\b")
# A `/` after one of these, or after `return`, starts a regex literal rather than a division.
REGEX_MAY_FOLLOW = "(,=:[!&|?{};+-*%<>~^"

_HUNK = re.compile(r"^@@ -\d+(?:,\d+)? \+(\d+)(?:,(\d+))? @@")
_MONTH = r"(?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)[a-z]*"
_DATE = rf"(?:\d{{4}}-\d{{2}}-\d{{2}}|{_MONTH}\.? (?:\d{{1,2}},? )?\d{{4}})"
_WHO = r"(?:(?<![\w.])@[A-Za-z][\w-]+|\b(?:by|per|from|asked|requested|said)\s+[A-Z][a-z]+|\b(?:Barry|[Oo]wner)\b)"
_PERSON_DATE = re.compile(rf"(?=.*{_DATE})(?=.*{_WHO})")
# A lone `#8` may be a standard's name (PKCS #8), so one digit counts only in brackets or after a word.
_NAMED_ISSUE = (
    r"\b(?:PR|pull request|issue)\s*#?\d+\b|\b(?:PRs|issues)\s*#\d+\b|\(#\d+\)|(?<![\w./-])[\w.-]+/[\w.-]+#\d+\b"
)
_ISSUE = re.compile(rf"{_NAMED_ISSUE}|(?<![\w&#/])#\d{{2,}}\b(?!-)", re.IGNORECASE)
# In HTML and CSS a lone number after a `#` is a colour.
_ISSUE_IN_PAGE = re.compile(_NAMED_ISSUE, re.IGNORECASE)
_SCRIPT = re.compile(r"<script\b(?![^>]*json)[^>]*>(.*?)</script", re.IGNORECASE | re.DOTALL)
_STYLE = re.compile(r"<style\b[^>]*>(.*?)</style", re.IGNORECASE | re.DOTALL)
_HTML_COMMENT = re.compile(r"<!--.*?-->|\{#.*?#\}", re.DOTALL)
_CSS_COMMENT = re.compile(r"/\*.*?\*/", re.DOTALL)
# An opening tag with an attribute or nothing, or a closing tag. `a <b && c> d` isn't one.
_HTML_TAG = re.compile(r"</?[a-z][a-z0-9-]*(?:\s+[a-z:-]+=|\s*/?>)")
# A long link, path or data URI can't be broken, so it doesn't count toward a line's length.
_LONG_ATTRIBUTE = re.compile(r"""=(["'])[^"']{60,}\1""")
# javascript.md asks for the line length. This leaves room for an element with several attributes.
HTML_LINE_MAX = 160
HTML_LINE_MESSAGE = "HTML line of {} characters: give each part a name first, then put one element on each line"
# general.md, Comments: a line or two. A fourth line is where a note starts.
COMMENT_LINES_MAX = 3
# A file's opening comment starts on line 1, or on line 2 under a shebang.
HEADER_STARTS_BY = 2
COMMENT_NOTE = "comment of {} lines: give the reason in a line or two, and put the rest in the commit or the PR"
# general.md, Comments: eight lines of text for a doc comment (a docstring, KDoc or JSDoc block).
DOC_LINES_MAX = 8
DOC_NOTE = "doc comment of {} lines: say what it is for in a few lines, and put the rest in the commit or the PR"
# The comment marks on a KDoc or JSDoc line: `/**`, `*` and `*/`.
_DOC_MARKS = re.compile(r"^\s*(?:/\*\*|\*(?!/))|\*/\s*$")
# Starts the part about what a function takes, returns or raises: `@param`, `:param` or `Args:`.
_ARGUMENT_TAG = re.compile(
    r"@(?:param|arg|argument|property|receiver|returns?|yields?|throws|exception)\b"
    r"|:(?:param|type|returns?|rtype|raises)\b"
    r"|(?:Args|Arguments|Returns|Yields|Raises):$"
)
EM_DASH = "\u2014"
EN_DASH = "\u2013"
# A dash has a word before it, so `# -- Rows` isn't one. It has no flag after it, so `npm test -- --watch` isn't one.
_TWO_HYPHENS = re.compile(r"[\s*/#<!-]*[^\s*/#<!-].*\s--(?=\s+[^\s-]|\s*$)")
_BACKTICKED = re.compile(r"`[^`]*`")
TWO_HYPHENS_NOTE = "two hyphens used as a dash: use a spaced hyphen, or backticks if it's a command"
DASH_MESSAGE = "em dash: the house dash is a spaced hyphen"
EN_DASH_MESSAGE = "en dash: this repo uses a plain hyphen, in a range of numbers too"
# The dashes a repo can refuse. Each has its setting, the character and the message to print.
DASH_SETTINGS = {
    "refuse_dashes": (EM_DASH, DASH_MESSAGE),
    "refuse_en_dashes": (EN_DASH, EN_DASH_MESSAGE),
}
# git calls a file binary if it finds a zero byte in this many bytes from the start.
BINARY_SNIFF_BYTES = 8000
ISSUE_MESSAGE = "comment cites an issue or PR; that belongs in the commit message"
PERSON_DATE_MESSAGE = "comment names a person and a date; that belongs in the commit message"

_NAME = r"[A-Za-z_$][\w$]*"
_JS_DECLARATION = re.compile(r"\b(?:var|let|const)\s+([^;=]+?)\s*(?:=|;|$|\bof\b|\bin\b)")
_JS_FOR_HEADER = re.compile(r"\bfor\s*(?:await\s*)?\(\s*(?=(?:var|let|const)\b)")
# A classic `for (let n = 2; ...; n++)` header: its counter may be any letter, as the repos' own checks already allow.
_JS_CLASSIC_FOR = re.compile(rf"\bfor\s*\(\s*(?:var|let)\s+({_NAME})\s*=[^;]*;")
_JS_CATCH = re.compile(rf"\bcatch\s*\(\s*({_NAME})")
_JS_FUNCTION = re.compile(r"\bfunction\b\s*\*?\s*[\w$]*\s*\(([^)]*)\)")
_JS_FUNCTION_NAME = re.compile(rf"\bfunction\b\s*\*?\s*({_NAME})")
# An object's key whose value is a function: `send: (maker) =>` or `send: async function`. A key
# starts a line or follows `{` or `,`, which keeps out `isReady ? first : (value) =>`.
_FUNCTION_VALUE = rf"(?:async\s+)?(?:function\b|\([^()]*\)\s*=>|{_NAME}\s*=>)"
_JS_FUNCTION_KEY = re.compile(rf"(?:^|[{{,])\s*({_NAME})\??\s*:\s*{_FUNCTION_VALUE}")
# The return type may not hold a `(`, or `send(name) : (value) =>` would read `name` as a parameter.
_JS_ARROW_PARAMS = re.compile(rf"(?:\(([^()]*)\)|\b({_NAME}))\s*(?::\s*[^=(]+?)?=>")
_KOTLIN_DECLARATION = re.compile(rf"\b(?:val|var)\s+({_NAME})")
_KOTLIN_DESTRUCTURE = re.compile(r"\b(?:val|var)\s+\(([^)]*)\)")
_KOTLIN_FOR = re.compile(r"\bfor\s*\(\s*\(?([^)]*?)\)?\s+in\b")
_KOTLIN_CATCH = re.compile(rf"\bcatch\s*\(\s*({_NAME})\s*:")
_KOTLIN_FUN = re.compile(r"\bfun\b[^(]*\(([^)]*)\)")
_KOTLIN_FUN_NAME = re.compile(rf"\bfun\b[^(]*?({_NAME})\s*\(")
_KOTLIN_LAMBDA = re.compile(r"\{\s*([\w\s,:<>?]+?)\s*->")


class CannotLook(Exception):
    pass


def git(*args):
    # A diff can quote a text file that isn't UTF-8.
    result = subprocess.run(["git", *args], capture_output=True, encoding="utf-8", errors="replace")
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


class Settings(NamedTuple):
    allowed: frozenset
    excludes: tuple
    # The message for each dash this repo refuses. Empty if it refuses none.
    message_by_dash: dict
    own_check: str


def repo_settings(lock_path=LOCK):
    """What the house-style repo's list of repos says about this one."""
    lock = json.loads(lock_path.read_text()) if lock_path.exists() else {}
    style = lock.get("style", {})
    return Settings(
        allowed=frozenset(style.get("allow", [])),
        excludes=tuple(style.get("exclude", [])),
        message_by_dash=dict(dash for setting, dash in DASH_SETTINGS.items() if style.get(setting)),
        own_check=lock.get("style_check") or "",
    )


def is_excluded(path, excludes):
    return (
        path.endswith(EXCLUDED_SUFFIXES)
        or any(part in EXCLUDED_PARTS for part in Path(path).parts)
        or any(path.startswith(prefix) for prefix in excludes)
    )


def is_test(path):
    """Whether a file is a test: in a test folder, or named like `page.test.js` or `page.spec.ts`."""
    file = Path(path)
    return any(part in TEST_FOLDERS for part in file.parts) or ".test." in file.name or ".spec." in file.name


def is_checked(path, settings):
    """Whether the check reads a file: code, or any file at all in a repo that refuses dashes."""
    if is_excluded(path, settings.excludes):
        return False
    refuses_dashes = bool(settings.message_by_dash)
    return refuses_dashes or path.endswith(SUFFIXES)


def is_text_file(path):
    """Whether path is a file git would call text. A submodule is a folder, so it isn't one."""
    if not Path(path).is_file():
        return False
    with open(path, "rb") as file:
        return b"\0" not in file.read(BINARY_SNIFF_BYTES)


def is_read(path, settings):
    return is_checked(path, settings) and is_text_file(path)


def read_source(path):
    """A file's text. Only code must be UTF-8: another text file may be in any encoding."""
    return Path(path).read_text(encoding="utf-8", errors="strict" if path.endswith(SUFFIXES) else "replace")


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


def changed_lines(base, files, settings):
    """{path: {line numbers added or changed}}, an untracked file counted whole."""
    diff = git("diff", "-U0", "--no-color", "--no-ext-diff", base, "--", *files)
    changed, path = {}, None
    for line in diff.splitlines():
        if line.startswith("+++ "):
            path = line[6:] if line.startswith("+++ b/") else None
        elif path and (hunk := _HUNK.match(line)):
            start, count = int(hunk.group(1)), int(hunk.group(2) or 1)
            changed.setdefault(path, set()).update(range(start, start + count))
    # A file the branch only cut lines from has no line to judge.
    edited = {path: lines for path, lines in changed.items() if lines and is_read(path, settings)}
    new_files = [path for path in untracked(files) if is_read(path, settings)]
    return edited | {path: set(range(1, read_source(path).count("\n") + 2)) for path in new_files}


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


def is_code(name):
    """Whether a two-letter name is a code (`fx`), not a word (`id`) or a letter and a number (`x0`)."""
    return len(name) == 2 and name.lower() not in TWO_LETTER_WORDS and not _NUMBERED.fullmatch(name.lower())


def coordinate_pairs(source):
    """Names the file uses as a pair, like `cx` and `cy`."""
    found = set(_COORDINATE.findall(source))
    return {name for name in found if name[0] + ("y" if name[1] == "x" else "x") in found}


def is_allowed(name, allowed):
    """Whether the repo allows this name on purpose, with or without a leading underscore."""
    return name in allowed or name.lstrip("_") in allowed


def refused(name, allowed, loop_variable=False):
    bare = name.lstrip("_")
    if is_allowed(name, allowed) or bare in ALWAYS_ALLOWED:
        return False
    if len(bare) == 1:
        return not (loop_variable and bare in LOOP_COUNTERS)
    return is_code(bare)


def length_of(name):
    return "two-letter" if len(name.lstrip("_")) == 2 else "one-letter"


def ruled_out_reason(name):
    """Why the Names section of general.md rules a name out, or None when it doesn't."""
    words = [word.lower() for word in _NAME_WORD.findall(name)]
    if "trouble" in words or "troubles" in words:
        return "says `trouble`: the message about what went wrong is a `problem`"
    if words == ["is", "bad"]:
        return "says a thing is bad: state the plain fact, like `requires_action`"
    if len(words) > 1 and words[0] == "did":
        return "starts with `did`: state a plain fact, like `missed_last_night`"
    # Two words only, as a longer one is often a phrase people use: `not_for_sale`.
    if len(words) == 2 and words[0] == "not" and words != NOT_FOUND:
        return "starts with `not`: name it for what it is, not what it lacks"
    return None


def naming_problem(name, allowed):
    """A finding for a name the file makes up that the Names section rules out, or None."""
    reason = None if is_allowed(name, allowed) else ruled_out_reason(name)
    return f"name `{name}` {reason}" if reason else None


def naming_problems(names, allowed):
    return [problem for name in names if (problem := naming_problem(name, allowed))]


def comment_findings(number, comment, issue=_ISSUE):
    found = []
    if _PERSON_DATE.match(comment):
        found.append((number, PERSON_DATE_MESSAGE))
    if issue.search(comment):
        found.append((number, ISSUE_MESSAGE))
    if EM_DASH in comment:
        found.append((number, DASH_MESSAGE))
    return found


def sets_own_attribute(node):
    """Whether a node sets an attribute on `self` or `cls`. Another object's names may be someone else's."""
    return (
        isinstance(node, ast.Attribute)
        and isinstance(node.ctx, ast.Store)
        and isinstance(node.value, ast.Name)
        and node.value.id in ("self", "cls")
    )


def python_declared(node):
    """The name a node makes up and what a finding calls it, or (None, None) for any other node."""
    if isinstance(node, ast.Name) and isinstance(node.ctx, ast.Store):
        return node.id, "name"
    if sets_own_attribute(node):
        return node.attr, "attribute name"
    if isinstance(node, ast.arg):
        return node.arg, "parameter"
    if isinstance(node, ast.ExceptHandler) and node.name:
        return node.name, "error name"
    if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef)):
        return node.name, "function name"
    return None, None


def python_comments(source):
    """The comment tokens of a Python file."""
    tokens = tokenize.generate_tokens(io.StringIO(source).readline)
    return [token for token in tokens if token.type == tokenize.COMMENT]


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
        name, kind = python_declared(node)
        if name is None or id(node) in one_liners:
            continue
        if refused(name, allowed, loop_variable=id(node) in loop_targets):
            advice = ": call it `error`" if kind == "error name" else ""
            found.append((node.lineno, f"{length_of(name)} {kind} `{name}`{advice}"))
        if problem := naming_problem(name, allowed):
            found.append((node.lineno, problem))
    try:
        for token in python_comments(source):
            found += comment_findings(token.start[0], token.string)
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
            regex_may_start = regex_may_follow(source, position)
        position += 1
    return "".join(code).split("\n"), "".join(comments).split("\n")


def template_end(source, start):
    """The index just past the template that opens at start. Its `${...}` parts may hold templates of their own."""
    position = start + 1
    while position < len(source):
        if source[position] == "\\":
            position += 2
        elif source[position] == "`":
            return position + 1
        elif source.startswith("${", position):
            position = expression_end(source, position + 2)
        else:
            position += 1
    return position


def regex_may_follow(source, position):
    """Whether a `/` after the character at position would start a regex literal, not divide."""
    return source[position] in REGEX_MAY_FOLLOW or source.endswith("return", 0, position + 1)


def comment_end(source, start):
    """The index just past the `//` or `/*` comment that opens at start."""
    closing = "\n" if source.startswith("//", start) else "*/"
    end = source.find(closing, start + 2)
    return len(source) if end == -1 else end + len(closing)


def expression_end(source, start):
    """The index just past the `}` that closes a template's `${...}`, whose code begins at start."""
    position, depth = start, 1
    regex_may_start = True
    while position < len(source) and depth:
        char = source[position]
        if source.startswith(("//", "/*"), position):
            position = comment_end(source, position)
            continue
        is_regex = char == "/" and regex_may_start
        if char in ('"', "'", "`") or is_regex:
            position = string_end(source, position, "/" if is_regex else char)
            regex_may_start = False
            continue
        if char == "{":
            depth += 1
        elif char == "}":
            depth -= 1
        if not char.isspace():
            regex_may_start = regex_may_follow(source, position)
        position += 1
    return position


def string_end(source, start, quote):
    """The index just past a string, template or regex literal that opens at start."""
    if quote == "`":
        return template_end(source, start)
    position = start + len(quote)
    in_class = False
    while position < len(source):
        if source[position] == "\\":
            position += 2
            continue
        if quote != '"""' and source[position] == "\n":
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
    """`a, b = 1, {c}, ...d: T` gives a, b and d; destructured parameters are not checked."""
    simple = []
    for name in split_at_commas(text):
        bare = name.strip().lstrip(".").split("=")[0].split(":")[0].strip().rstrip("?")
        if re.fullmatch(_NAME, bare):
            simple.append(bare)
    return simple


def split_at_commas(text):
    """The parts of text between its top-level commas."""
    parts, depth, current = [], 0, []
    for char in text + ",":
        if char in "([{<":
            depth += 1
        elif char in ")]}>":
            depth -= 1
        if char == "," and depth == 0:
            parts.append("".join(current))
            current = []
        else:
            current.append(char)
    return parts


def pattern_names(text):
    """Names a destructuring makes up. `[a, [b]]` gives both. `{ key: c, d }` gives c: d is the object's own name."""
    pattern = text.strip()
    if pattern[:1] not in ("{", "["):
        return []
    names = []
    for part in split_at_commas(re.sub(r"[}\]]$", "", pattern[1:])):
        if pattern[0] == "{":
            _, _, part = part.partition(":")
        target = part.strip().lstrip(".")
        names += pattern_names(target) or parameter_names(target)
    return names


def arrow_parameters(match):
    """The text of an arrow's parameters: what its brackets hold, or its one bare name."""
    return match.group(2) if match.group(1) is None else match.group(1)


def javascript_line_findings(line, allowed):
    found = []
    # Every name the line makes up, for the Names check at the end.
    declared = [match.group(1) for match in _JS_FUNCTION_NAME.finditer(line)]
    declared += [match.group(1) for match in _JS_FUNCTION_KEY.finditer(line)]
    loop_starts = {match.end() for match in _JS_FOR_HEADER.finditer(line)}
    counters = {match.group(1) for match in _JS_CLASSIC_FOR.finditer(line)}
    for match in _JS_DECLARATION.finditer(line):
        may_count = not match.group(0).startswith("const") or match.start() in loop_starts
        names = parameter_names(match.group(1)) + pattern_names(match.group(1))
        declared += names
        for name in names:
            if name in counters:
                continue
            if refused(name, allowed, loop_variable=may_count):
                found.append(f"{length_of(name)} name `{name}`")
    for match in _JS_CATCH.finditer(line):
        declared.append(match.group(1))
        if refused(match.group(1), allowed):
            found.append(f"{length_of(match.group(1))} error name `{match.group(1)}`: call it `err` or `error`")
    callables = [(match.group(1), function_is_long(line, match.end())) for match in _JS_FUNCTION.finditer(line)]
    callables += [
        (arrow_parameters(match), arrow_is_long(line, match.end())) for match in _JS_ARROW_PARAMS.finditer(line)
    ]
    for parameters, is_long in callables:
        names = parameter_names(parameters)
        declared += names
        if not is_long:
            continue
        for name in names:
            if refused(name, allowed):
                found.append(f"{length_of(name)} parameter `{name}` in a function longer than a line")
    return found + naming_problems(declared, allowed)


def count_tags(text):
    return len(_HTML_TAG.findall(text))


def long_html_findings(source):
    """Lines past HTML_LINE_MAX with two tags or more inside a string or template, which Prettier can't wrap."""
    source_lines = source.split("\n")
    if all(len(source_line) <= HTML_LINE_MAX for source_line in source_lines):
        return []
    code_lines, comment_lines = mask(source)
    found = []
    for number, source_line in enumerate(source_lines, 1):
        tags_outside_strings = count_tags(code_lines[number - 1]) + count_tags(comment_lines[number - 1])
        tags_in_strings = count_tags(source_line) - tags_outside_strings
        length_without_long_values = len(_LONG_ATTRIBUTE.sub('=""', source_line))
        if length_without_long_values > HTML_LINE_MAX and tags_in_strings > 1:
            found.append((number, HTML_LINE_MESSAGE.format(len(source_line))))
    return found


def kotlin_line_findings(line, allowed):
    found = []
    # Every name the line makes up, for the Names check at the end.
    declared = [match.group(1) for match in _KOTLIN_FUN_NAME.finditer(line)]
    for match in _KOTLIN_FOR.finditer(line):
        names = parameter_names(match.group(1))
        declared += names
        for name in names:
            if refused(name, allowed, loop_variable=True):
                found.append(f"{length_of(name)} loop variable `{name}`")
    for match in _KOTLIN_DECLARATION.finditer(line):
        counter = match.group(0).startswith("var")
        declared.append(match.group(1))
        if refused(match.group(1), allowed, loop_variable=counter):
            found.append(f"{length_of(match.group(1))} name `{match.group(1)}`")
    for match in _KOTLIN_DESTRUCTURE.finditer(line):
        names = parameter_names(match.group(1))
        declared += names
        for name in names:
            if refused(name, allowed):
                found.append(f"{length_of(name)} name `{name}`")
    for match in _KOTLIN_CATCH.finditer(line):
        declared.append(match.group(1))
        if refused(match.group(1), allowed):
            found.append(f"{length_of(match.group(1))} error name `{match.group(1)}`: call it `error`")
    for match in _KOTLIN_FUN.finditer(line):
        names = parameter_names(match.group(1))
        declared += names
        for name in names:
            if refused(name, allowed):
                found.append(f"{length_of(name)} parameter `{name}`")
    for match in _KOTLIN_LAMBDA.finditer(line):
        if not block_stays_open(line, match.start()):
            continue
        names = parameter_names(match.group(1))
        declared += names
        for name in names:
            if refused(name, allowed):
                found.append(f"{length_of(name)} parameter `{name}` in a lambda longer than a line")
    return found + naming_problems(declared, allowed)


def braced_findings(source, allowed, kotlin):
    code, comments = mask(source, kotlin=kotlin)
    line_findings = kotlin_line_findings if kotlin else javascript_line_findings
    found = []
    for number, line in enumerate(code, 1):
        found += [(number, message) for message in line_findings(line, allowed)]
        found += comment_findings(number, comments[number - 1])
    return found


def only_inside(pattern, source):
    """The page with all but the pattern's group blanked. Line numbers stay the same."""
    parts, position = [], 0
    for match in pattern.finditer(source):
        parts += ["\n" * source.count("\n", position, match.start(1)), match.group(1)]
        position = match.end(1)
    return "".join(parts) + "\n" * source.count("\n", position)


def block_comment_lines(source, pattern):
    """Each line of the comments that pattern matches, as (line number, text)."""
    numbered = []
    for match in pattern.finditer(source):
        first_line = source.count("\n", 0, match.start()) + 1
        numbered += enumerate(match.group(0).split("\n"), first_line)
    return numbered


def page_comment_lines(source):
    """Each line of comment in a page's HTML and CSS, as (line number, text). Its scripts are read as JavaScript."""
    in_styles = block_comment_lines(only_inside(_STYLE, source), _CSS_COMMENT)
    return block_comment_lines(source, _HTML_COMMENT) + in_styles


def page_comment_findings(numbered_lines):
    """What is wrong in the lines of HTML and CSS comments, by line."""
    found = []
    for number, line in numbered_lines:
        found += comment_findings(number, line, issue=_ISSUE_IN_PAGE)
    return found


def html_findings(source, allowed):
    found = braced_findings(only_inside(_SCRIPT, source), allowed, kotlin=False)
    return found + page_comment_findings(page_comment_lines(source))


def dash_findings(source, message_by_dash):
    return [
        (number, message)
        for number, line in enumerate(source.split("\n"), 1)
        for dash, message in message_by_dash.items()
        if dash in line
    ]


def findings_for(path, source, allowed):
    if not path.endswith(SUFFIXES):
        return []
    allowed = allowed | coordinate_pairs(source)
    if path.endswith(PYTHON):
        return python_findings(source, allowed)
    if path.endswith(HTML):
        return html_findings(source, allowed)
    if path.endswith(CSS):
        return page_comment_findings(block_comment_lines(source, _CSS_COMMENT))
    found = braced_findings(source, allowed, kotlin=path.endswith(KOTLIN))
    # A test may hold a page as served, or the HTML it expects, on one long line.
    if path.endswith(JAVASCRIPT) and not is_test(path):
        found += long_html_findings(source)
    return found


def comment_only_lines(path, source):
    """The numbers of the lines of a Python, JavaScript or Kotlin file that hold a comment and no code."""
    if path.endswith(PYTHON):
        return [token.start[0] for token in python_comments(source) if token.line.lstrip().startswith("#")]
    code_lines, comment_lines = mask(source, kotlin=path.endswith(KOTLIN))
    numbered = enumerate(comment_lines, 1)
    return [number for number, comment in numbered if comment.strip() and not code_lines[number - 1].strip()]


def numbered_comments(path, source):
    """Each line of comment in a file, as (line number, text)."""
    if path.endswith(PYTHON):
        return [(token.start[0], token.string) for token in python_comments(source)]
    if path.endswith(CSS):
        return block_comment_lines(source, _CSS_COMMENT)
    if path.endswith(HTML):
        _, script_comments = mask(only_inside(_SCRIPT, source))
        return [*enumerate(script_comments, 1), *page_comment_lines(source)]
    _, comments = mask(source, kotlin=path.endswith(KOTLIN))
    return list(enumerate(comments, 1))


def is_doc_block(line):
    return line.lstrip().startswith("/**")


def comment_blocks(numbers, source_lines):
    """Comment lines that touch, as (first, last). A `/**` block is always one of its own."""
    blocks = []
    for number in numbers:
        first, last = blocks[-1] if blocks else (None, None)
        touches = last == number - 1
        after_doc_block = touches and is_doc_block(source_lines[first - 1]) and "*/" in source_lines[last - 1]
        if touches and not after_doc_block and not is_doc_block(source_lines[number - 1]):
            blocks[-1] = (first, number)
        else:
            blocks.append((number, number))
    return blocks


class Note(NamedTuple):
    first_line: int
    last_line: int
    message: str


def count_text_lines(lines):
    """Count the lines of text in a doc comment, leaving out what the function takes, returns and raises."""
    count, in_arguments = 0, False
    for line in lines:
        text = line.strip()
        # A blank line or another tag ends the part about arguments.
        if not text or text.startswith("@"):
            in_arguments = False
        if _ARGUMENT_TAG.match(text):
            in_arguments = True
        if text and not in_arguments:
            count += 1
    return count


def long_comments(path, source):
    """A note for each comment that is too long. One that opens a file can be any length."""
    source_lines = source.split("\n")
    found = []
    for first_line, last_line in comment_blocks(comment_only_lines(path, source), source_lines):
        if first_line <= HEADER_STARTS_BY:
            continue
        lines = source_lines[first_line - 1 : last_line]
        if is_doc_block(lines[0]):
            length = count_text_lines(_DOC_MARKS.sub("", line) for line in lines)
            limit, message = DOC_LINES_MAX, DOC_NOTE
        else:
            length, limit, message = len(lines), COMMENT_LINES_MAX, COMMENT_NOTE
        if length > limit:
            found.append(Note(first_line, last_line, message.format(length)))
    return found


def long_docstrings(source):
    """A note for each long docstring on a function or class. One that opens a file can be any length."""
    found = []
    for node in ast.walk(ast.parse(source)):
        if not isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef)):
            continue
        length = count_text_lines((ast.get_docstring(node) or "").split("\n"))
        if length > DOC_LINES_MAX:
            docstring = node.body[0]
            found.append(Note(docstring.lineno, docstring.end_lineno, DOC_NOTE.format(length)))
    return found


def two_hyphen_lines(path, source):
    """A note for each comment line that uses two hyphens as a dash."""
    return [
        Note(number, number, TWO_HYPHENS_NOTE)
        for number, comment in numbered_comments(path, source)
        if _TWO_HYPHENS.match(_BACKTICKED.sub("``", comment))
    ]


def comment_notes(changed):
    """A note for each long comment or docstring, and each two-hyphen dash, on lines the branch touched."""
    notes = []
    for path, changed_numbers in sorted(changed.items()):
        if not path.endswith(SUFFIXES):
            continue
        source = Path(path).read_text(encoding="utf-8")
        found = two_hyphen_lines(path, source)
        if path.endswith(PYTHON + JAVASCRIPT + KOTLIN):
            found += long_comments(path, source)
        if path.endswith(PYTHON):
            found += long_docstrings(source)
        for note in sorted(found):
            if not changed_numbers.isdisjoint(range(note.first_line, note.last_line + 1)):
                notes.append(f"{path}:{note.first_line}: {note.message}")
    return notes


def check(changed, settings):
    report = []
    for path, lines in sorted(changed.items()):
        source = read_source(path)
        found = findings_for(path, source, settings.allowed) + dash_findings(source, settings.message_by_dash)
        # A set, because an em dash in a comment is found both ways.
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
        settings = repo_settings()
        base = args.base or default_base()
        changed = changed_lines(base, files, settings)
        report = check(changed, settings)
        report += shell_findings(changed_scripts(base, files, settings.excludes))
        notes = comment_notes(changed)
    except CannotLook as error:
        print(f"style check could not look: {error}", file=sys.stderr)
        return 2
    except Exception as error:
        # Exit 1 means findings, so anything unforeseen (a broken lock.json, a file too deep for ast) is a 2.
        print(f"style check could not look: {error!r}", file=sys.stderr)
        return 2
    if notes:
        print("\n".join(notes), file=sys.stderr)
        print(
            "\nThese are notes, from general.md (Comments) and writing.md (Punctuation)."
            " They don't fail a run over the whole branch."
            " In a PR that only moves code, leave them for the follow-up.\n",
            file=sys.stderr,
        )
    if report:
        print("\n".join(report), file=sys.stderr)
        print(
            "\nThe house rules refuse these on changed lines: general.md (rule 1, Names and Comments),"
            " javascript.md (HTML in code), writing.md (Punctuation) and practice.md (Shell scripts),"
            " all in .house/style/."
            " A name the repo allows on purpose goes in the house-style repo's list, with the reason.",
            file=sys.stderr,
        )
        return 1
    # Named files mean the edit hook is asking, and it only passes on a finding.
    notes_count_as_findings = bool(files)
    return 1 if notes and notes_count_as_findings else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
