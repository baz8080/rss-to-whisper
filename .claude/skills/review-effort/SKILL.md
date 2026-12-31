---
name: "review-effort"
description: "Use whenever reviewing code, running /code-review, or opening or finishing a pull request, to pick the review effort level and number of rounds."
---

# Review effort

Scale review effort to the change. At most two review rounds, then hand back to Barry.

- **Very small, well understood change** (docs, a one-line fix, a rename): one **low** review.
- **Normal change**: **medium** review, then **medium or low** on the fixes.
- **Large or risky change** (security, data, payments, migrations, wide refactors): **high** review, then **medium** on the fixes.
- **xhigh** (or max) only after asking Barry first and getting a yes.

Pick the level up front from the size and risk of the diff. After the second round, stop reviewing and hand back, even if the review raised more points; list what's left in the reply.

## Review summary (always, when a PR is done)

Put this in the PR description and in the reply to Barry:

- **First review:** level, and why that level.
- **Second review:** level and why, or why there wasn't one.
- **Further reviews:** recommended or not, and why.
- **Simplify:** what `/simplify` found in each round and what was fixed, or "nothing to fix".
- **Cold read:** where the fresh reader stopped and what was fixed, or "nothing stopped it".

Run `/simplify` in every round, against `.house/style/` and the repo's `docs/code-style.md`. Do the cold read. Give a fresh reader only the functions the branch added or changed and the style pages. It lists each place it had to stop and work something out. Run the words check too: a fresh reader, given only the new or changed words and `.house/style/writing.md`, flags lines a person wouldn't say. The `finish-pr` skill runs the whole sequence.

If a project's own CLAUDE.md or project instructions give a different review rule, follow those instead.