# How a change lands

The same in every repo. A repo's CLAUDE.md may add steps (a data check, browser tests on the Mac)
but does not change these.

## Branch, draft, ready

1. Every change goes on a branch and through a PR. Never commit to `main`. Merge only when Barry
   says "merge".
2. Open every PR as a **draft**. CI skips drafts, so push as often as is useful.
3. Run the repo's checks locally before every push (format check, lint, style check, the
   affected tests). Don't rely on CI to find failures.
4. Do the review rounds below **while the PR is still a draft**.
5. Mark the PR ready **once**, when the batch of work and its reviews are done. That starts the
   CI run that counts; aim for one or two CI runs per PR. Push your last commit, wait a few
   seconds, then mark the PR ready. If you do both at once, GitHub can cancel the CI run.
6. If more notes arrive on a ready PR, turn it back into a draft, make the changes, review them,
   and mark it ready again.
7. Merge `main` into a branch only when it conflicts or the change depends on something new on
   `main`.
8. Run CI again by hand (`gh run rerun <run id>`) only when the last run was cancelled or its runner
   failed. If a test failed, find out why first. Don't keep re-running it in the hope that it passes.
   That hides an unreliable test. Never push an empty commit or reopen a PR for a fresh run.
9. Keep a PR to 400 changed lines at most. Count lines added and lines removed, but not tests,
   lockfiles, generated files or copied house files. If a PR is bigger, split it before Barry sees
   it, or say at the top of its description why it has to be that big.

## Before marking ready: review, simplify, guide

Run the `finish-pr` skill, which does these in order. Each step has its own skill, and each can
also be run on its own. In a move PR, anything they find in the moved code goes in the follow-up
issue or PR (`general.md`, Changing existing code).

1. **`/review-effort`**: pick the review level from the size and risk of the diff and run the
   review rounds (at most two). Review the branch's own commits by range
   (`/code-review medium origin/main...HEAD`), not by PR number.
2. **`/simplify`** in every review round, in full, against `.house/style/` and the repo's
   `docs/code-style.md`. Fix what it finds that those rules cover.
3. **Cold read** in every review round. Give a fresh agent the functions the branch added or
   changed, whole, with `.house/style/` and the repo's `docs/code-style.md`. Don't give it the PR's
   description, the diff or the thread. It reads as a senior engineer new to the code, and lists
   each place it had to stop and work something out: a name, a condition, an input it had to go and
   find, a comment it had to read to follow the code. Fix those, or say why not in the Review
   summary.
4. **Words** in every review round. List every new or changed line people read: page and admin
   text, hints, messages, emails, docs and code comments. Give them to a fresh
   agent with only `.house/style/writing.md`, not the code or the diff. It reads each line aloud
   and flags any a person wouldn't say, with a plainer version. Rewrite what it flags.
5. **`/review-guide`**: write the PR's **Where to look** section on the last push of the round.

## What the PR description must hold

The house CI check refuses a ready PR whose description is missing any of these:

```
## New words
- "Tags for all their items." (the maker page, under Tags)

## Review summary
- **First review:** <level>, and why that level.
- **Second review:** <level> and why, or why there wasn't one.
- **Further reviews:** recommended or not, and why.
- **Simplify:** what /simplify found and what was fixed, or "nothing to fix".
- **Cold read:** where the fresh reader stopped and what was fixed, or "nothing stopped it".

## Where to look
**Read closely** ...
**Skim** ...
**Skip** ...
```

New words lists each new or changed line people will read, and where it shows. It leaves out
code comments. Barry can then read the words without hunting through the diff. A PR with none says
"None". The same New words, summary and Read closely list go in the reply to Barry.

Under Read closely, link each file and line number to those lines at the PR's head commit. Use the
commit's first 7 characters, because very long addresses can break. The link covers the whole
function or block, so Barry can open it and read. A link to one line is fine when that line is all
there is to read. Its text then gives the line number: `[verify.py:29](...#L29)`. The house check
refuses a file and line number with no link. It also refuses a link to one line when the link's
text doesn't give the line number. In Where to look, it refuses any link with its address in
backticks.

## The repo's CI

The house check (`house.yml`) is the same everywhere. The repo's own CI workflow follows the same
shape, so a fix found in one repo applies to all. `.house/verify.py` checks the permissions and
`runs-on` lines in `ci.yml` or `tests.yml`:

- It runs on pushes to `main` and on ready PRs, and skips a change that only touches `docs/`,
  `notes/` or Markdown files. A repo short of Actions minutes may run weekly instead of on every
  push, and says so in the workflow.
- `permissions: contents: read` at the top, widened only for the job that needs more.
- A new push cancels an older run on a PR branch, never a run on `main`.
- `runs-on: ${{ vars.CI_RUNNER || 'ubuntu-latest' }}`, so a repo can move to another runner without
  a code change. A private repo with a runner at home sets `CI_RUNNER` to `mini`, which is
  the Mac mini. If the mini is off, runs wait for it. To go back to GitHub's runners, delete the
  variable. A public repo stays on GitHub's runners. Anyone can open a PR there, and their code
  must not run at home. A run that needs a different machine names it. In local-gifts, the
  `ci-m5m` label on a PR does this.
- `.github/dependabot.yml` is written by the house-style repo and keeps actions and packages
  current. A version that must not move is listed, with its reason, in the house style's list of
  repos.

## The house files

`.house/` and the `.claude/skills/` it lists are copied from the house-style repo and checked in
CI by `.house/verify.py`. Don't edit them here: change them in the house-style repo, and a sync
PR brings the change to every repo. A repo's own additions go in `docs/code-style.md` and its own
CLAUDE.md.
