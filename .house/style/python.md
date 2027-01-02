# Python

Adds to `general.md`. Everything there applies.

## Tools

- **uv** pins the interpreter (`.python-version`) and the dev tools. `requires-python` in
  `pyproject.toml` is the floor the code must run on; ruff takes its target version from it, so it
  never suggests syntax the floor cannot run.
- **ruff format** owns layout. **ruff check** runs the shared rule set. Both settings live in
  `.house/ruff.toml`, which the repo extends:

  ```toml
  [tool.ruff]
  extend = ".house/ruff.toml"
  extend-exclude = ["art"]   # the repo may add excludes, per-file ignores and `src`
  ```

  The repo must not set `line-length`, `select`, `ignore` or their `extend-` forms itself;
  `.house/verify.py` refuses it.
  Change them in the house-style repo so every repo moves together.
- Before anything ships, in the order CI runs them, so an early failure is cheap:

  ```bash
  uv run ruff format --check
  uv run ruff check
  <the repo's style check>   # named in the repo's CLAUDE.md
  <the repo's tests>
  ```

## Default tools

One tool per job, the same in every Python repo. A repo that picks another says why in an owner's
rule; the differences listed here already have their reason.

- **Packages:** uv, with `uv.lock` committed and CI running `uv sync --locked`. A repo with no
  uv project (standalone scripts, or an app whose packages come from apt on the Pi) runs ruff as
  `uvx ruff@<version>`, with that version written once in its CI and used the same way in its
  CLAUDE.md commands.
- **Version:** one current Python pinned in `.python-version`, the same in every repo, and the
  same `requires-python`. A repo whose code runs on the Raspberry Pi, or is used by one that does,
  keeps a 3.11 floor, and a floor below the pin gets its own CI leg.
- **Tests:** pytest, with `monkeypatch` for fakes. A standard-library-only repo whose tests must
  run under plain `python3` uses unittest and `unittest.mock`. pytest-xdist only where the suite is
  slow, with its time stated beside the setting.
- **HTTP:** `urllib.request` for a plain GET or a small JSON POST. `requests` where urllib would
  need hand-written plumbing: retries, a session that keeps cookies or a login, a multipart
  upload, a large download streamed to disk. A repo that depends on `requests` may use it for every
  call, so it has one HTTP client. Past that (async, HTTP/2, a client the service ships), use what
  fits and give the reason in the repo's `docs/code-style.md`. Never import a library that only
  arrives as another package's dependency.
- **Command line:** argparse. **Data:** json, csv and sqlite3. **HTML parsing:** `html.parser`
  and ElementTree.
- **Page templates:** plain HTML filled by the repo's build, with every value escaped (statusui's
  `assemble` on the status sites). Jinja2, sandboxed, only where pages are edited outside the code.
- **Type checker:** none.

## Rules particular to Python

- `except OSError as error`, `with open(path) as file`. Never `e`, `f` or `fh`.
- A one-letter name is fine in a comprehension or `lambda` that fits on one line. A
  comprehension that spans lines names its variable.
- A row that travels as a tuple or JSON array is a `NamedTuple` or dataclass with named fields
  (general 2), not indexed by position.
- Standard library first. A runtime dependency is a decision for Barry, stated in the PR; some
  repos ship to a Raspberry Pi by copying files and declare none.
- Return a value directly. Don't name it on one line to return it on the next (ruff's `RET504`).
- Imports are sorted by ruff (`I`). No wildcard imports.
- Tests name what they assert (`test_closed_station_keeps_last_status`) and carry no docstring
  that repeats the name.
