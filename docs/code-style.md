# Code style

The rules every change follows. `scripts/check_style.py` enforces the naming and comment rules on the lines a
branch adds or changes; ktlint and ruff own layout.

1. **Names say what a thing is.** No one-letter names outside a one-line lambda like `.map { x -> x.id }` or a
   Python comprehension or `lambda`. Loop counters `i`, `j`, `k` (in `for`, or a `var` stepped by hand) are fine;
   `catch` and `except` name the exception `error`, never `e`. Functions are named for what they return or do. Cryptic
   two-letter codes in names, strings and fixtures break the spirit too.
2. **One name, one job.** Look for a shared helper before writing one, and give two helpers one name only if
   they do the same thing:
   - `pipeline/…/Utils.kt`: `escapeFilename`, `timeToSeconds`, `resolvePath`, `createPath`
   - `WhisperRun.sha256` for an audio file's hash
   - `web/…/models/SearchModels.kt`: `formatTimestamp`
3. **Functions fit a screen** (about 50 lines). Pull steps out under names that read as an outline.
4. **One thing per line.** `./gradlew ktlintFormat` and `ruff format` own layout; don't pack logic into one
   long expression.
5. **Comments give the reason**, in a line or two, as CLAUDE.md sets out: an external system's behaviour, a
   measurement, a trap. Who, when, and issue or PR numbers go in the commit message. A deliberate owner's rule
   stays as a plain sentence ("Owner's rule: …") so nobody undoes it.
6. **No dead code**, stale comments or commented-out code.
7. **CSS reuses shared looks.** Colours come from the `--app-*` variables in `styles.css`, padding, margins
   and gaps from the `--app-space-*` scale, and class names are words. A look two rules share, such as the
   bordered card or the sticky bar, is one rule listing both selectors.

Tidy the code a change touches, not the whole file. When a fix touches lines that break rule 1, fix those
lines in the same PR — a changed line is a new line, so rename every use of the name — and offer the rest of
the file as its own PR.

## Checking

```bash
python3 scripts/check_style.py              # lines changed since the branch left main
python3 scripts/check_style.py path/A.kt    # just these files
python3 -m unittest scripts/test_check_style.py
```

It exits 1 with findings and 2 when it could not look. In a pull request's CI run it compares against the
merge's first parent.

Formatting-only commits are listed in `.git-blame-ignore-revs`; run
`git config blame.ignoreRevsFile .git-blame-ignore-revs` once to have `git blame` skip them.
