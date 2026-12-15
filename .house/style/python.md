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
  extend-exclude = ["art"]   # the repo may add excludes and per-file ignores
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

## Rules particular to Python

- `except OSError as error`, `with open(path) as file`. Never `e`, `f` or `fh`.
- A one-letter name is fine in a comprehension or `lambda` that fits on one line. A
  comprehension that spans lines names its variable.
- A row that travels as a tuple or JSON array is a `NamedTuple` or dataclass with named fields
  (general 2), not indexed by position.
- Standard library first. A runtime dependency is a decision for Barry, stated in the PR; some
  repos ship to a Raspberry Pi by copying files and declare none.
- Imports are sorted by ruff (`I`). No wildcard imports.
- Tests name what they assert (`test_closed_station_keeps_last_status`) and carry no docstring
  that repeats the name.
