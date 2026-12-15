"""Check that this repo's house-style files are as the house-style repo wrote them.

    python3 .house/verify.py             # the managed files, CLAUDE.md's block, the ruff settings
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
RUFF_SETTINGS_OWNED_BY_HUB = ("line-length", "select", "extend-select", "ignore")
PR_BODY_SECTIONS = {
    "## Review summary": "the review summary heading",
    "**First review:**": "the first review's level and reason",
    "**Second review:**": "the second review's level, or why there wasn't one",
    "**Further reviews:**": "whether further reviews are recommended",
    "**Simplify:**": "what /simplify found and fixed",
    "## Where to look": "the Where to look section (review-guide skill)",
}


def managed_file_findings(lock):
    findings = []
    for path, expected_hash in lock["files"].items():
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


def ruff_settings(config_path):
    with open(config_path, "rb") as file:
        config = tomllib.load(file)
    if config_path.name == "pyproject.toml":
        config = config.get("tool", {}).get("ruff")
    return config


def ruff_findings():
    candidates = [REPO / "ruff.toml", REPO / ".ruff.toml", REPO / "pyproject.toml"]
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
        return report(
            pr_body_findings(body),
            "Run the finish-pr skill (or /review-effort, /simplify, then /review-guide) and put "
            "its sections in the PR description. See .house/workflow/pull-requests.md.",
        )

    try:
        lock = json.loads(LOCK.read_text())
    except (OSError, ValueError) as error:
        print(f"could not read {LOCK.relative_to(REPO)}: {error}")
        return 2
    findings = managed_file_findings(lock) + claude_md_findings()
    if "python" in lock.get("languages", []):
        findings += ruff_findings()
    return report(
        findings,
        f"These files come from {lock['hub']}. Change them there; a sync PR brings the change here. "
        "Repo-only rules go in docs/code-style.md and this repo's own CLAUDE.md.",
    )


if __name__ == "__main__":
    sys.exit(main())
