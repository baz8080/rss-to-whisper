---
name: finish-pr
description: "Use when a pull request's work is done and before marking it ready for review, or when asked to finish, wrap up or get a PR ready: runs review-effort's review rounds with /simplify, a cold read and the words check in each, then review-guide, and writes the PR description sections the house CI check requires."
---

# Finish a PR

The house rule for every repo (`.house/workflow/pull-requests.md`): before a PR is marked ready,
run the review rounds with `/simplify`, the cold read and the words check, then write Where to
look. This skill runs them in order.
The PR stays a draft until the last step.

## Steps

1. **Check the branch.** `git status -sb`; everything committed and pushed; the repo's local
   checks pass (format check, lint, style check, affected tests).
2. **Pick the level.** Load the `review-effort` skill and pick the first review's level from the
   size and risk of the diff. Say the level and the reason in one line.
3. **Round one.**
   - Run `/code-review <level> origin/main...HEAD`.
   - Run `/simplify` in full on the same range, against `.house/style/` and the repo's
     `docs/code-style.md`.
   - Do the cold read. Give a fresh agent the functions the branch added or changed, whole, with
     `.house/style/` and the repo's `docs/code-style.md`. Don't give it the PR's description, the
     diff or this conversation. Ask it to read as a senior engineer new to the code and list each
     place it had to stop and work something out: a name, a condition, an input it had to go and
     find, a comment it had to read to follow the code.
   - Check the words. List every new or changed line people read: page and admin text, hints,
     messages, emails, docs and code comments. Give the list to a fresh agent with only
     `.house/style/writing.md`, not the code. It reads each line aloud and flags any a person
     wouldn't say, with a plainer version.
   - Fix what the four checks found, if it's in scope. In a move PR, anything they find in
     the moved code goes in the follow-up issue or PR (`general.md`, Changing existing code). Run the
     checks again, then commit and push.
4. **Round two**, if `review-effort` calls for one. Run `/code-review` at the lower level it
   names, then `/simplify`, the cold read and the words check, on the fixes only. Stop after round
   two even if more was raised; list what's left.
5. **Where to look.** Load the `review-guide` skill and write the section against the head commit.
6. **Write the description.** Update the PR body, keeping everything else as it was and replacing
   any earlier copies of these three sections:

   ```
   ## New words
   - "<each new or changed line people read, outside code comments>" (<where it shows>)
   or: None

   ## Review summary
   - **First review:** <level>, and why.
   - **Second review:** <level> and why, or why there wasn't one.
   - **Further reviews:** recommended or not, and why.
   - **Simplify:** what it found and what was fixed, or "nothing to fix".
   - **Cold read:** where the fresh reader stopped and what was fixed, or "nothing stopped it".

   ## Where to look
   ...
   ```

7. **Mark ready** unless Barry asked to keep it as a draft. This starts the one CI run that
   counts, including the house check that these sections are present.

For steps 6 and 7, use whatever reaches GitHub in this session. Locally that is `gh pr edit` and
`gh pr ready`. In a cloud session `gh`'s GraphQL calls can be refused: use the session's GitHub
tools, or the REST API (`PATCH /repos/OWNER/REPO/pulls/N` with a `body` for the description).

8. **Reply to Barry** with the New words, the review summary and the Read closely list only.

## When not to run all of it

- A sync PR from the house-style repo: no review rounds; it only copies reviewed files.
- A PR that only changes docs or wording gets one low review and the full words check. Run
  `/simplify` and the cold read on any code it touches. If it touches no code, the Cold read line
  says there was none to read. Where to look can be a single Skip line. The sections are still
  required.
