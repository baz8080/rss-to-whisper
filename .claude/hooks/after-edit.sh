#!/usr/bin/env bash
# PostToolUse hook for Edit/Write: format the edited file, then run the style check on it.
# Findings go to stderr with exit 2, which Claude Code hands back to the session.
# No -e or pipefail: a missing formatter or a failed check must never block the edit.
set -u
file=$(python3 -c 'import json, sys; print(json.load(sys.stdin).get("tool_input", {}).get("file_path", ""))')
case "$file" in
  *.py)
    command -v ruff >/dev/null && ruff format --quiet "$file"
    ;;
  *.kt | *.kts)
    # The gradle plugin formats the whole project, too slow per edit; ktlintFormat before committing covers it.
    command -v ktlint >/dev/null && ktlint --format --log-level=error "$file"
    ;;
  *)
    exit 0
    ;;
esac
cd "$(dirname "$0")/../.." || exit 0
output=$(python3 scripts/check_style.py "$file" 2>&1)
case $? in
  1)
    echo "$output" >&2
    exit 2
    ;;
  *) exit 0 ;;
esac
