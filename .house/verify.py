"""Check that this repo's house-style files are as the house-style repo wrote them.

    python3 .house/verify.py             # the managed files, CLAUDE.md's block, the edit hook, the ruff and CI settings
    python3 .house/verify.py --pr-body   # the PR description (from $PR_BODY) has its sections

Exits 1 on findings and 2 when it could not look. Copied here from the house-style repo, which
is where any change to it, or to the files it checks, is made.
"""

import hashlib
import json
import os
import re
import sys
import tomllib
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
LOCK = REPO / ".house" / "lock.json"
CLAUDE_IMPORT = "@.house/CLAUDE.md"
CLAUDE_SETTINGS = ".claude/settings.json"
# The repo's own CI is one of these. Release and scheduled workflows choose their own runner and permissions.
CI_WORKFLOWS = ("ci.yml", "tests.yml")
HOUSE_RUNNER = "${{ vars.CI_RUNNER || 'ubuntu-latest' }}"
# These two read a workflow that has been through without_comments.
# The top-level `permissions:` and the indented lines under it.
_PERMISSIONS = re.compile(r"^permissions:.*(?:\n[ \t]+.*)*", re.MULTILINE)
# A job's `runs-on:` and the rest of its value, on lines that are indented further or start with a dash.
_RUNS_ON = re.compile(r"^([ \t]+)runs-on:.*(?:\n\1(?:[ \t]|-).*)*", re.MULTILINE)
RUFF_SETTINGS_OWNED_BY_HUB = ("line-length", "select", "extend-select", "ignore", "extend-ignore")
WHERE_TO_LOOK = "## Where to look"
PR_BODY_SECTIONS = {
    "## New words": "the New words section: the words people read that this PR adds or changes, or None",
    "## Review summary": "the review summary heading",
    "**First review:**": "the first review's level and reason",
    "**Second review:**": "the second review's level, or why there wasn't one",
    "**Further reviews:**": "whether further reviews are recommended",
    "**Simplify:**": "what /simplify found and fixed",
    "**Cold read:**": "the cold read: where a fresh reader of the code stopped and what was fixed",
    WHERE_TO_LOOK: "the Where to look section (review-guide skill)",
}
# PRs a script or dependency bot opens to copy or bump files reviewed elsewhere skip the PR-body
# check: a script puts AUTOMATED_MARKER in the PR body; a dependency bot is known by its login.
# This is a reminder that catches a forgotten step, not a security boundary: anyone can copy the
# marker or push to a bot's PR.
AUTOMATED_MARKER = "<!-- house-style: automated PR, files reviewed elsewhere -->"
DEPENDENCY_BOTS = {"dependabot[bot]", "renovate[bot]"}
_NEXT_GROUP_OR_HEADING = re.compile(r"\*\*Skim|\*\*Skip|^\*\*|^#+ ", re.MULTILINE)
# [text](address). The text may hold a pair of square brackets, and the address may have a title after it.
_MARKDOWN_LINK = re.compile(r'\[(?P<text>(?:[^\[\]]|\[[^\]]*\])*)\]\((?P<address>[^)\s]+)(?:\s+"[^"]*")?\)')
# [text](`` https://...): an address in backticks, which GitHub shows as text and not as a link.
_LINK_IN_BACKTICKS = re.compile(r"\]\(\s*`+\s*(?P<address>https?://[^\s)`]+)")
_WEB_ADDRESS = re.compile(r"https?://[^\s)>]+")
_ONE_LINE_ANCHOR = re.compile(r"(?P<file_name>[^/#]+)#L(?P<line>\d+)$")
# A file and a line as people write them: `site.py:10` or `lib/sort.js:31-40`.
_FILE_AND_LINE = re.compile(r"[\w./-]+\.(?P<extension>[A-Za-z][A-Za-z0-9]{0,7}):\d+(?:-\d+)?")
# `example.com:8080` is a host and its port, not a file and line.
HOST_ENDINGS = {"com", "org", "net", "ie", "io", "dev", "uk", "local", "lan"}
UNLINKED_LINES_MESSAGE = (
    "Read closely names {named} without a link: link it to those lines at the PR's head commit, as in #L10-L20"
)
ONE_LINE_LINK_MESSAGE = (
    "Read closely links one line of {file_name} (#L{line}): link the whole function or block, as in #L10-L20. "
    "If that line is all there is to read, put the line number in the link's text, like [{file_name}:{line}]"
)
LINK_IN_BACKTICKS_MESSAGE = (
    "A link in Where to look is broken: its address is in backticks. {address} Take the backticks out, and "
    "shorten the commit to 7 characters. Very long addresses can pick up backticks when the description is saved."
)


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


def without_comments(workflow):
    """A workflow without its comments and blank lines, so that each block is one run of lines."""
    lines = [line.partition("#")[0].rstrip() for line in workflow.splitlines()]
    return "\n".join(line for line in lines if line)


def ci_workflow_findings():
    """Where the repo's CI breaks the rules in pull-requests.md on permissions and runners."""
    findings = []
    for name in CI_WORKFLOWS:
        path = REPO / ".github" / "workflows" / name
        if not path.exists():
            continue
        workflow = without_comments(path.read_text(encoding="utf-8"))
        permissions = _PERMISSIONS.search(workflow)
        if permissions is None:
            findings.append(
                f"{name}: no permissions at the top level: add `permissions:` with `contents: read` under it"
            )
        elif "write" in permissions.group(0):
            findings.append(f"{name}: the top-level permissions can write: give write access to the job that needs it")
        runs_on_blocks = [found.group(0) for found in _RUNS_ON.finditer(workflow)]
        if any("ubuntu-" in block and "vars.CI_RUNNER" not in block for block in runs_on_blocks):
            findings.append(f"{name}: a job names GitHub's runner: use runs-on: {HOUSE_RUNNER}")
    return findings


def is_automated_pr(body, author):
    return AUTOMATED_MARKER in body or author in DEPENDENCY_BOTS


def where_to_look_text(body):
    """What is written under Where to look, up to the next heading of its level."""
    return body.partition(WHERE_TO_LOOK)[2].partition("\n## ")[0]


def link_in_backticks_findings(where_to_look):
    links = _LINK_IN_BACKTICKS.finditer(where_to_look)
    return [LINK_IN_BACKTICKS_MESSAGE.format(address=link["address"]) for link in links]


def read_closely_text(body):
    """What is written under Read closely in Where to look, up to the next group or heading."""
    after_its_name = where_to_look_text(body).partition("**Read closely")[2]
    return _NEXT_GROUP_OR_HEADING.split(after_its_name.lstrip(":*"), maxsplit=1)[0]


def gives_line_number(link_text, line):
    """Whether a link's text ends its file name with this one line: `sort.js:31`, not `sort.js:31-48`."""
    return re.search(rf":{line}(?![\d-])", link_text) is not None


def one_line_link_findings(read_closely):
    """Each link to one line whose text doesn't give the line number, so it may be one line by accident."""
    links = [(link["text"], link["address"]) for link in _MARKDOWN_LINK.finditer(read_closely)]
    bare_addresses = _WEB_ADDRESS.findall(_MARKDOWN_LINK.sub("", read_closely))
    links_without_text = [("", address.rstrip(".,;:")) for address in bare_addresses]
    findings = []
    for link_text, address in links + links_without_text:
        anchor = _ONE_LINE_ANCHOR.search(address)
        if anchor and not gives_line_number(link_text, anchor["line"]):
            findings.append(ONE_LINE_LINK_MESSAGE.format(file_name=anchor["file_name"], line=anchor["line"]))
    return findings


def unlinked_line_findings(read_closely):
    """Each file and line written as plain text, where a link to those lines belongs."""
    without_links = _MARKDOWN_LINK.sub("", read_closely)
    # A bare address is a link already, and its host and port can look like a file and line.
    plain_text = _WEB_ADDRESS.sub("", without_links)
    files_and_lines = [
        found[0] for found in _FILE_AND_LINE.finditer(plain_text) if found["extension"] not in HOST_ENDINGS
    ]
    return [UNLINKED_LINES_MESSAGE.format(named=named) for named in dict.fromkeys(files_and_lines)]


def pr_body_findings(body):
    missing_sections = [
        f"PR description is missing {description} ({marker})"
        for marker, description in PR_BODY_SECTIONS.items()
        if marker not in body
    ]
    read_closely = read_closely_text(body)
    return (
        missing_sections
        + link_in_backticks_findings(where_to_look_text(body))
        + unlinked_line_findings(read_closely)
        + one_line_link_findings(read_closely)
    )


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
            "Run the finish-pr skill (or /review-effort, /simplify, the cold read, the words check, then "
            "/review-guide) and put its sections in the PR description. See .house/workflow/pull-requests.md.",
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
        findings += edit_hook_findings(lock.get("edit_hook")) + ci_workflow_findings()
        if "python" in languages:
            findings += ruff_findings()
    except (OSError, UnicodeDecodeError, json.JSONDecodeError, tomllib.TOMLDecodeError) as error:
        print(f"could not read a house file: {error}")
        return 2
    return report(
        findings,
        f"The house files come from {hub}. Change them there, and a sync PR brings the change here. "
        "Repo-only rules go in docs/code-style.md and this repo's own CLAUDE.md. "
        'The CI rules are under "The repo\'s CI" in .house/workflow/pull-requests.md.',
    )


if __name__ == "__main__":
    sys.exit(main())
