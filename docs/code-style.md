# Code style

Adds to `.house/style/`. Everything there applies.

## Shared helpers

Look here before writing a helper:

- `pipeline/…/Utils.kt`: `escapeFilename`, `timeToSeconds`, `resolvePath`, `createPath`
- `WhisperRun.sha256` for an audio file's hash
- `web/…/models/SearchModels.kt`: `formatTimestamp`

## CSS

Colours come from the `--app-*` variables and padding, margins and gaps from the `--app-space-*` scale, both
defined at the top of `web/src/main/resources/META-INF/resources/styles.css`. Shared looks such as the bordered
card and the sticky bar are one rule listing every selector that has them.

## Style check

```bash
python3 scripts/check_style.py              # lines changed since the branch left main
python3 scripts/check_style.py path/A.kt    # just these files
python3 -m unittest scripts/test_check_style.py
```

Blind spots: it finds Kotlin names with per-line patterns, not a parser, so an unusual layout can slip past
it; and it does not look for two-letter codes or function length, which are left to review.
