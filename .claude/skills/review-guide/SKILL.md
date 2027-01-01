---
name: "review-guide"
description: "Use when opening, finishing or updating a pull request, or when asked where to look in a PR, to add a short Where to look section that sorts the changes by how much human attention they need."
---

# Review guide: where Barry's eyes are worth spending

Barry reads PRs to learn and to catch what the tools miss, not to re-check a docstring. Every PR description ends with a **Where to look** section that sorts the diff into three groups, so he can spend his time on the few places that need a person.

This sits alongside `review-effort` (which picks the automated review level and writes the review summary). Put Where to look right after that summary. It works in any repo and language.

## When to write it

- When a PR is marked ready, or when asked about an existing PR. Line numbers move with every push, so write it (or refresh it) on the last push of a round, not on each one.
- For someone else's or an earlier thread's PR: read the whole diff, the PR body's test plan, and look for the repo's tests of each changed file before sorting. Only change that PR's description once Barry says yes.

## The three groups

**Read closely**: a person should read these lines. Something here is wrong in a way tests or a review bot would not catch, or the cost of it being wrong is high.
- Changed behaviour a user or the data will feel, especially a change to shared code other features use.
- Writes, updates, deletes, migrations, schema changes, cache invalidation, anything that runs once on real data (a full rebuild, a backfill).
- Money and prices, emails or messages that go out, auth, keys and secrets, permissions, anything public that was private.
- Paths no test covers. Say which test is missing rather than just "untested".
- Judgement calls the thread made: a threshold, a fallback, a rule about what counts, a choice between two readings of the ask. Name the choice so Barry can disagree with it.
- Concurrency, caching, ordering, and "keep the old value when the read fails" logic.

**Skim**: glance to see it is what it says.
- New logic that has direct tests naming its cases (say which test file).
- Moves and renames that a check proved unchanged (AST compare, byte-identical build).
- Templates and CSS that were looked at in a rendered page or screenshot.
- New tests and CI steps: check they assert the right thing, not every line.
- Plumbing: a new parameter passed through, an import, a model field.

**Skip**: nothing here can break anything a test would not already shout about.
- Comments, docstrings, docs and README text, CLAUDE.md.
- Formatting, lockfiles, generated files, snapshots.
- Wording-only changes to log lines.

When in doubt between two groups, pick the higher one and say why in the reason. Never put a line in Skip because it is boring if it changes behaviour.

## How to write it

```
## Where to look

**Read closely** (about N of M changed lines)
- [file.py:120-148](link) `function_name`: one sentence on why a person should read it.

**Skim**
- [Thing.kt](link): why it is lower risk (what proves it).

**Skip**
- CLAUDE.md, docstrings in index.py, styles.css variable.
```

- Link each Read closely entry to the lines at the PR's head commit: `https://github.com/OWNER/REPO/blob/SHORT_SHA/path#L120-L148`. SHORT_SHA is the first 7 characters of the head commit. Line numbers are the head file's, not the diff's.
- Link the whole function or block, from its first line to its last. Barry opens the link to read the code, so it should show all of it. Link one line only when that line is all there is to read. Then put the line number in the link's text: `[verify.py:29](...#L29)`.
- The house check reads these links. It refuses a file and line number with no link. It also refuses a link to one line when the link's text doesn't give the line number.
- Keep every address under 140 characters, including in Skim. The short commit does this for most files. In a cloud session, an address of 148 characters or more is saved with backticks and spaces around it, which breaks the link.
- After updating the description, read it back from GitHub. Check there are no backticks or spaces around the addresses.
- One sentence per entry, in plain words: what could go wrong, or what choice was made. Not a summary of the code.
- Read closely: usually 2 to 6 entries; more than 8 means the PR is too big or the sorting too cautious. Skim and Skip can be one line of file names each.
- Give the rough line counts per group so Barry sees how much he can let go.
- Be honest about proof. "Covered by `SpeakersTest`" only when a test names that case; "rendered and checked" only when it was. If something was not run (a real-data step, a browser test), say so in Read closely.
- Order Read closely by risk, highest first.

## Where it goes

- In the PR description, after the review summary, replacing any earlier Where to look section. Keep everything else in the body as it was.
- In the reply to Barry, give only the Read closely list, or a link to the PR's section if it is long.