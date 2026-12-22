# Code style

Adds to `.house/style/`. Everything there applies. This repo's notes, where a settled decision is stated once, are
`docs/ROADMAP.md`.

## Owner's rules

- Owner's rule, records.md Decisions 1: decisions go in `docs/ROADMAP.md`. `notes/` is git-ignored here, for private
  notes about the feeds.
- Owner's rule, practice.md Dates and times 3: an episode's date is its UTC date. It is part of the episode's folder
  name, so moving to Dublin days would rename folders.
- Owner's rule, practice.md Dates and times 3: the podcasts page shows when the index was built in the server's own
  time zone, not Dublin's. Anyone can run this project, and they expect their local time.

## Shared helpers

Look here before writing a helper:

- `pipeline/…/Utils.kt`: `escapeFilename`, `timeToSeconds`, `resolvePath`, `createPath`, and `writeWhole` for any file
  another process reads. The transcript pair keeps its own writer, `TranscriptArtifactWriter`
- `WhisperRun.sha256` for an audio file's hash
- `web/…/models/SearchModels.kt`: `formatTimestamp`

## CSS

Colours come from the `--app-*` variables and padding, margins and gaps from the `--app-space-*` scale, both
defined at the top of `web/src/main/resources/META-INF/resources/styles.css`.

`pico.classless.min.css` beside it is an unedited copy from the `@picocss/pico` npm package. To upgrade Pico, replace
that file.

## Style check

```bash
python3 scripts/check_style.py              # lines changed since the branch left main
python3 scripts/check_style.py path/A.kt    # just these files
python3 -m unittest scripts/test_check_style.py
```

Blind spot: it finds Kotlin names with per-line patterns, not a parser, so an unusual layout can slip past it.
