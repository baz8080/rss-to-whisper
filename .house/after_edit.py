"""Claude Code's edit hook: format the file Claude edited, then check the lines it changed.

Runs from .claude/settings.json after each Edit or Write, with the event as JSON on stdin. Exit 2
means findings: they go to stderr, and Claude fixes them in the same turn. Exit 1 means the file
could not be formatted or checked: it shows why and doesn't block the edit. Copied from the
house-style repo. Change it there.
"""

import json
import os
import re
import shlex
import shutil
import subprocess
import sys
from pathlib import Path
from typing import NamedTuple

import style_check

HOUSE = Path(__file__).resolve().parent
PRETTIER_SUFFIXES = style_check.JAVASCRIPT + style_check.CSS
PRETTIER = Path("node_modules", ".bin", "prettier")
TIMEOUT_SECONDS = 60
_PINNED_RUFF = re.compile(r"\bruff(?:@|==)(\d+\.\d+\.\d+)")


class Outcome(NamedTuple):
    status: int
    message: str


def run(command, cwd):
    try:
        done = subprocess.run(command, cwd=cwd, capture_output=True, text=True, timeout=TIMEOUT_SECONDS)
    except (OSError, subprocess.TimeoutExpired) as error:
        return Outcome(127, f"{command[0]}: {error}")
    return Outcome(done.returncode, f"{done.stdout.strip()}\n{done.stderr.strip()}".strip())


def edited_file():
    """The file the event names, or None when there isn't one."""
    try:
        path = Path(json.load(sys.stdin)["tool_input"]["file_path"]).resolve()
    except (ValueError, KeyError, TypeError):
        return None
    return path if path.is_file() else None


def git_folders(folder):
    """A checkout's shared .git folder and its top folder, or None outside git."""
    wanted = ("--path-format=absolute", "--git-common-dir", "--show-toplevel")
    try:
        return style_check.git("-C", str(folder), "rev-parse", *wanted).splitlines()
    except style_check.CannotLook:
        return None


def checkout_of(path):
    """The top of the checkout holding path, when it is this repo or a worktree of it."""
    here, there = git_folders(HOUSE), git_folders(path.parent)
    if here is None or there is None:
        return None
    (our_git, _), (their_git, top) = here, there
    return Path(top).resolve() if our_git == their_git else None


def pinned_ruff(top):
    """The ruff version a repo with no uv project pins in its CI workflow, or None."""
    for workflow in sorted((top / ".github" / "workflows").glob("*.yml")):
        pin = _PINNED_RUFF.search(workflow.read_text(encoding="utf-8"))
        if pin:
            return pin.group(1)
    return None


def ruff_command(top):
    installed = top / ".venv" / "bin" / "ruff"
    if installed.exists():
        return [str(installed)]
    version = pinned_ruff(top)
    if version and shutil.which("uvx"):
        return ["uvx", f"ruff@{version}"]
    if shutil.which("ruff"):
        return ["ruff"]
    return ["uvx", "ruff"] if shutil.which("uvx") else None


def prettier_folder(top, path):
    """The folder Prettier is installed in: the top folder, or one below it that has its own package.json."""
    folders = (top / parent for parent in reversed(path.relative_to(top).parents))
    return next((folder for folder in folders if (folder / PRETTIER).exists()), None)


def format_file(top, path):
    """Format the file in place. Returns None when there is no formatter for it here."""
    if path.suffix in style_check.PYTHON and (top / ".house" / "ruff.toml").exists():
        ruff = ruff_command(top)
        return run([*ruff, "format", "--quiet", "--force-exclude", str(path)], top) if ruff else None
    if path.suffix in PRETTIER_SUFFIXES and (top / ".prettierrc.json").exists():
        # Prettier reads .prettierignore only from the folder it runs in.
        folder = prettier_folder(top, path)
        prettier = folder and [str(folder / PRETTIER), "--write", "--log-level", "warn", str(path)]
        return run(prettier, folder) if prettier else None
    if path.suffix in style_check.KOTLIN and shutil.which("ktlint"):
        # The Gradle plugin formats the whole project, too slow for every edit.
        return run(["ktlint", "--format", "--log-level=error", str(path)], top)
    return None


def is_read_by_shared_check(path, excludes):
    return style_check.is_checked(path, excludes) or style_check.is_script(path, excludes)


def check_commands(top, relative_path, settings):
    """The commands for the shared style check, then the repo's own if it has one."""
    commands = []
    if is_read_by_shared_check(relative_path, settings.excludes):
        # The repo's Python may be newer than the system one, which then can't parse its code.
        python = top / ".venv" / "bin" / "python"
        commands.append([str(python) if python.exists() else sys.executable, str(top / ".house" / "style_check.py")])
    if settings.own_check:
        commands.append(shlex.split(settings.own_check))
    return [[*command, relative_path] for command in commands]


def main():
    path = edited_file()
    top = checkout_of(path) if path else None
    if top is None:
        return 0
    os.chdir(top)
    relative_path = str(path.relative_to(top))
    settings = style_check.repo_settings(top / ".house" / "lock.json")
    if style_check.is_excluded(relative_path, settings.excludes):
        return 0
    findings, trouble = [], []
    formatted = format_file(top, path)
    if formatted and formatted.status != 0:
        trouble.append(formatted.message)
    for command in check_commands(top, relative_path, settings):
        checked = run(command, top)
        if checked.status == 1:
            findings.append(checked.message)
        elif checked.status != 0:
            trouble.append(checked.message)
    if not findings and not trouble:
        return 0
    print("\n".join(findings + trouble), file=sys.stderr)
    return 2 if findings else 1


if __name__ == "__main__":
    sys.exit(main())
