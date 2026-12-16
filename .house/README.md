# .house

The house style shared by all of Barry's main repos: the style pages for each language, the way a
PR lands, the shared ruff settings, and the check that keeps them as written. The house-style
repo, baz8080/baz8080-house-style, writes everything here, along with `.claude/skills/review-effort`,
`review-guide` and `finish-pr`, `.github/workflows/house.yml`, `.github/dependabot.yml`, a
JavaScript repo's `.prettierrc.json` (where it has a `package.json`), and the house-style block in
`CLAUDE.md`.

- Don't edit these files here. `.house/verify.py` fails CI when they differ from `lock.json`.
- To change a rule, change it in baz8080/baz8080-house-style. A sync PR then brings it to every repo.
- A rule only this repo needs goes in `docs/code-style.md` or this repo's own `CLAUDE.md`.
