"""Check that this repo's house-style files are as the house-style repo wrote them.

    python3 .house/verify.py             # the managed files, CLAUDE.md's block, the edit hook, the ruff settings
    python3 .house/verify.py --pr-body   # the PR description (from $PR_BODY) has its sections

Exits 1 on findings and 2 when it could not look. Copied here from the house-style repo, which
is where any change to it, or to the files it checks, is made.
"""

import hashlib
import json
import os
import sys
import tomllib
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
LOCK = REPO / ".house" / "lock.json"
CLAUDE_IMPORT = "@.house/CLAUDE.md"
CLAUDE_SETTINGS = ".claude/settings.json"
RUFF_SETTINGS_OWNED_BY_HUB = ("line-length", "select", "extend-select", "ignore", "extend-ignore")
PR_BODY_SECTIONS = {
    "## New words": "the New words section: the words people read that this PR adds or changes, or None",
    "## Review summary": "the review summary heading",
    "**First review:**": "the first review's level and reason",
    "**Second review:**": "the second review's level, or why there wasn't one",
    "**Further reviews:**": "whether further reviews are recommended",
    "**Simplify:**": "what /simplify found and fixed",
    "## Where to look": "the Where to look section (review-guide skill)",
}
# PRs a script or dependency bot opens to copy or bump files reviewed elsewhere skip the PR-body
# check: a script puts AUTOMATED_MARKER in the PR body; a dependency bot is known by its login.
# This is a reminder that catches a forgotten step, not a security boundary: anyone can copy the
# marker or push to a bot's PR.
AUTOMATED_MARKER = "<!-- house-style: automated PR, files reviewed elsewhere -->"
DEPENDENCY_BOTS = {"dependabot[bot]", "renovate[bot]"}


def managed_file_findings(managed_hashes):
    findings = []
    for path, expected_hash in managed_hashes.items():
        file = REPO / path
        if not file.exists():
            findings.append(f"{path}: missing")
        elif hashlib.sha256(file.read_bytes()).hexdigest() != expected_hash:
            findings.append(f"{path}: edited here")
    return findings


def claude_md_findings():
    claude_md = REPO / "CLAUDE.md"
    if not claude_md.exists() or CLAUDE_IMPORT not in claude_md.read_text():
        return [f"CLAUDE.md: the house-style block importing {CLAUDE_IMPORT} is missing"]
    return []


def edit_hook_findings(edit_hook):
    """Check only that the house hook is there and unchanged. The other Claude settings are the repo's own."""
    if edit_hook is None:
        return []
    path = REPO / CLAUDE_SETTINGS
    claude_settings = json.loads(path.read_text()) if path.exists() else {}
    if edit_hook in claude_settings.get("hooks", {}).get("PostToolUse", []):
        return []
    return [f"{CLAUDE_SETTINGS}: the house edit hook is missing or was changed"]


def ruff_settings(config_path):
    with open(config_path, "rb") as file:
        config = tomllib.load(file)
    if config_path.name == "pyproject.toml":
        config = config.get("tool", {}).get("ruff")
    return config


def ruff_findings():
    # The order ruff itself looks in.
    candidates = [REPO / ".ruff.toml", REPO / "ruff.toml", REPO / "pyproject.toml"]
    configs = [(path, ruff_settings(path)) for path in candidates if path.exists()]
    configs = [(path, settings) for path, settings in configs if settings is not None]
    if not configs:
        return ['no ruff settings found: add [tool.ruff] extend = ".house/ruff.toml"']
    path, settings = configs[0]
    findings = []
    if settings.get("extend") != ".house/ruff.toml":
        findings.append(f'{path.name}: ruff must have extend = ".house/ruff.toml"')
    sections = [("", settings), ("lint.", settings.get("lint", {}))]
    for prefix, section in sections:
        for key in RUFF_SETTINGS_OWNED_BY_HUB:
            if key in section:
                findings.append(f"{path.name}: ruff {prefix}{key} is set here; it belongs to the hub")
    return findings


def is_automated_pr(body, author):
    return AUTOMATED_MARKER in body or author in DEPENDENCY_BOTS


def pr_body_findings(body):
    return [
        f"PR description is missing {what} ({marker})"
        for marker, what in PR_BODY_SECTIONS.items()
        if marker not in body
    ]


def report(findings, advice):
    for finding in findings:
        print(finding)
    if findings:
        print(f"\n{advice}")
        return 1
    return 0


def main():
    if "--pr-body" in sys.argv[1:]:
        body = os.environ.get("PR_BODY")
        if body is None:
            print("PR_BODY is not set")
            return 2
        if is_automated_pr(body, os.environ.get("PR_AUTHOR", "")):
            print("automated PR: no review summary needed")
            return 0
        return report(
            pr_body_findings(body),
            "Run the finish-pr skill (or /review-effort, /simplify, the words check, then /review-guide) "
            "and put its sections in the PR description. See .house/workflow/pull-requests.md.",
        )

    try:
        lock = json.loads(LOCK.read_text())
        if not (isinstance(lock, dict) and "hub" in lock and isinstance(lock.get("files"), dict)):
            raise ValueError("not a house lock: needs hub and a files table")
    except (OSError, ValueError) as error:
        print(f"could not read {LOCK.relative_to(REPO)}: {error}")
        return 2
    hub, managed_hashes, languages = lock["hub"], lock["files"], lock.get("languages", [])
    # A file that can't be read or parsed means the check could not look (exit 2); any other error
    # is a bug in a check, and shows as a traceback.
    try:
        findings = managed_file_findings(managed_hashes) + claude_md_findings()
        findings += edit_hook_findings(lock.get("edit_hook"))
        if "python" in languages:
            findings += ruff_findings()
    except (OSError, UnicodeDecodeError, json.JSONDecodeError, tomllib.TOMLDecodeError) as error:
        print(f"could not read a house file: {error}")
        return 2
    return report(
        findings,
        f"These files come from {hub}. Change them there; a sync PR brings the change here. "
        "Repo-only rules go in docs/code-style.md and this repo's own CLAUDE.md.",
    )


if __name__ == "__main__":
    sys.exit(main())
