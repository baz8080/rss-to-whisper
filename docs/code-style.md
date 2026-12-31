# Code style

Adds to `.house/style/`. Everything there applies. This repo's notes, where a settled decision is stated once, are
`docs/ROADMAP.md`.

## Owner's rules

- Owner's rule, records.md Decisions 1: decisions go in `docs/ROADMAP.md`. `notes/` is git-ignored here, for private
  notes about the feeds.
- Owner's rule, practice.md Dates and times 3: an episode's date is its UTC date. It is part of the episode's folder
  name, so moving to local days would rename folders.

## Shared helpers

Look here before writing a helper:

- `pipeline/…/Utils.kt`: `escapeFilename`, `timeToSeconds`, `resolvePath`, `createPath`, and `writeWhole` for any file
  another process reads. The transcript pair keeps its own writer, `TranscriptArtifactWriter`
- `WhisperRun.sha256` for an audio file's hash
- `web/…/models/SearchModels.kt`: `formatTimestamp`
- `pipeline/src/test/…/TestFakes.kt`, for pipeline tests: `buildPipeline`, `makeFeed`, `makeEntry`, `whisperJson`,
  `transcription`, `fakeResponse`, `logged`, `loggedAtError`, and the fakes `FakeFeedService`, `FakeTranscriber`,
  `FakeSpeechDetector` and `FakeSpeakerDiarizer`

## CSS

Colours come from the `--app-*` variables and padding, margins and gaps from the `--app-space-*` scale, both
defined at the top of `web/src/main/resources/META-INF/resources/styles.css`.

`pico.classless.min.css` beside it is an unedited copy from the `@picocss/pico` npm package. To upgrade Pico, replace
that file.
