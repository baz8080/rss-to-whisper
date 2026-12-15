# CLAUDE.md

## Project overview

Three-stage pipeline for podcast transcription and full-text search:

1. **`pipeline`** (Kotlin) — downloads RSS episodes and POSTs the MP3 to a whisper.cpp HTTP server, which decodes and resamples it server-side. Writes `transcript.json` alongside each audio file, keeping the MP3.
2. **`index.py`** (Python 3) — walks the data directory, reads `transcript.json` files, and loads them into a SQLite FTS5 database.
3. **`web`** (Kotlin / Quarkus) — REST server on port 8080 serving a full-text search UI over the SQLite database.

## Build

```bash
./gradlew build          # build everything
./gradlew ktlintCheck    # lint check (ktlint is enforced)
./gradlew ktlintFormat   # auto-fix lint issues
```

## Running

### Pipeline (transcription)

```bash
./transcribe [command] [options]
```

With no command it is a normal run over the feeds. The other commands are `retranscribe`, `retime`, `diarize`,
`name-speakers` (each on `<targets>`: episode paths or ids, `--list <file>` or `--flagged [--limit n]`), `verify`,
`list-defects`, `find-recurring-audio`, `add-recurring-audio`, `add-voices`, `dump-feed-markup` and
`dump-audio-chapters`. `./transcribe --help` lists them, and `./transcribe <command> --help` shows each one's options.
They are parsed in `Args.kt` into the sealed `Command` in `Command.kt`, which `Main.kt` dispatches.

`--dry-run` reports what a run would do — every filter applied, nothing downloaded,
decoded or created, and the whisper server never contacted.

`./transcribe` is a wrapper that runs `:pipeline:installDist` and execs the launcher,
passing arguments through. `./gradlew :pipeline:run` still works for a single instance.

Configuration comes from `pipeline/.env` — copy `pipeline/.env.example` and fill in:
- `PIPELINE_CONFIG_PATH` — path to your `pods.yaml`
- `PIPELINE_DATA_DIRECTORY` — where transcripts are stored, and audio unless the next is set
- `PIPELINE_AUDIO_DIRECTORY` — optional; where the mp3s go instead, under the same `<podcast>/<episode>` layout
- `PIPELINE_WHISPER_SERVER_URL` — URL of the whisper HTTP server
- `PIPELINE_VERBOSE` — set to `true` to enable debug logging
- `PIPELINE_WHISPER_MODEL` — optional label for the model the server loaded, recorded with each decode

Each of those has a command-line equivalent that takes precedence (`--config`, `--data-dir`,
`--audio-dir`, `--whisper-url`, `--verbose`/`--no-verbose`), which is how two instances run side by side:

```bash
./transcribe --config ~/pods-b.yaml --whisper-url http://localhost:8082
```

Configure `pods.yaml` with:
- `podcasts` — list of RSS feeds with `name`, `url`, and `collections` tags
- `skip_after_consecutive` — stop processing a feed after N already-transcribed episodes in a row (default: 20)
- `recover_orphans` — transcribe episodes that aged out of the feed before being processed (default: true)
- `orphan_recovery_limit` — cap orphan recoveries per run across all podcasts (default: 0, no limit)
- `initial_prompt` — the prompt sent with a feed's decodes, written in its `language`; set per podcast or top-level. A podcast that sets it must set `language` too, and neither may be `auto`

`language` is checked against whisper's own code list at startup — an unrecognised one
would otherwise decode in the wrong language silently.

- `notify_url` — POST the run's summary line here as text/plain when a run finishes (optional)

Warnings and errors are mirrored to `<data-dir>/logs/pipeline-errors.log`, and the run
prints a warning/error count when it finishes. Every run also writes what it did to
`<data-dir>/logs/run-<stamp>.json`, copied to `logs/latest-run.json`.

`transcript.json` and `words.jsonl.gz` are written only together, by `writeTranscriptArtifacts`,
and carry the same run id (`whisper_run.run_id`, and `run` on every word line). Nothing else may
write either file. `verify` lists every episode whose pair disagrees, and
`retranscribe --list <file>` re-transcribes such a list. `list-defects` lists every episode with a loop,
stretch-copy, echo or prompt leak, in a form `retranscribe --list` reads.

With `vad_binary`/`vad_model` set, every decode cuts the speech VAD hears into chunks of one whisper window and sends
each as its own mp3 clip, unprompted; a chunk with a loop, stretch-copy or prompt leak, or back without punctuation, is
decoded again with other settings. `chunked_decode: false` in `pods.yaml` decodes whole files instead, as does a feed
whose language is `auto`.

`retime` (with VAD, no decode) moves words and cues whisper timed before their speech to just before where VAD hears
it start. `vad_cache` in `pods.yaml` (optional) is a folder of
VAD results per episode (`<podcast>__<episode>.json`), read before running VAD and written after.

`diarize` (no decode) writes each episode's speaker turns to `speaker-turns.json`,
keyed on its audio's SHA-256, with sherpa-onnx run by the bundled `diarize.py` under `diarize_python` (with
`diarize_segmentation_model`/`diarize_embedding_model` in `pods.yaml`, and `diarize_threads` per run, default 4; needs
ffmpeg). The turns never go into the pair. With those settings, a normal run also diarizes each episode it decodes; a failure
there is a warning, never a failed episode or run.
Where an episode has them, a loop, cycle or echo whose laps are each one voice, changing at every lap, and whose repeats
whisper was sure of, is not a defect.

Diarizing also writes each speaker's voice print to `voice-prints.json`. `add-voices <labels.tsv>` stores named
speakers in the `voices` folder (`pods.yaml`), and `name-speakers` writes each
episode's `speaker-names.json`: the nearest named voice of its show, or any `ad:` voice, at cosine 0.65 or more
(0.80 for an ad labelled in another show). With
`voices` set, diarizing names as it goes. Neither file goes into the pair.

`find-recurring-audio <podcast> <out-dir>` fingerprints a show's episodes with `fpcalc`
(`fingerprint_binary`, optional `fingerprint_cache` in `pods.yaml`) and lists the sounds heard in several of them, to be
labelled by ear; `add-recurring-audio <labels.tsv>` stores the labelled ones in the `recurring_audio` folder.

`retranscribe --flagged` selects least-recently-attempted first, tracked by a
`retranscribe-attempted` file per episode, so its limit is a rolling window.
`retranscribe --force` keeps a worse-scoring decode for explicitly named targets, and is
refused alongside `--flagged`.

Apart from diarizing's ffmpeg, no external tools are required on `PATH` — transcription is HTTP-only against the whisper.cpp server, which handles audio decoding itself.

### Indexer

```bash
python3 index.py /path/to/data_directory [--db /path/to/podcasts.db]
```

Requires an FTS5-capable SQLite. The script prefers `pysqlite3` and falls back to the
stdlib `sqlite3` module, exiting with a clear error if neither build has FTS5.

Run this after the pipeline has produced new transcripts, and after `--name-speakers`: it also loads each episode's
speaker names and turns, but only where `speaker-names.json` was matched from the current `voice-prints.json` and
`speaker-turns.json`. A naming-only change updates those columns without re-reading the transcript.

### Web server

Development (hot reload):
```bash
./gradlew :web:quarkusDev
```

Production:
```bash
./gradlew :web:build
java -jar web/build/quarkus-app/quarkus-run.jar
```

The web module reads `web/.env`:
```
APP_DB_PATH=/path/to/podcasts.db
APP_DATA_URL=http://your-data-server:port
APP_AUDIO_URL=http://your-audio-server:port   # optional; defaults to APP_DATA_URL
```

## Code style

- Kotlin throughout (JVM 21), ktlint enforced — run `./gradlew ktlintFormat` before committing
- Always run `./gradlew ktlintFormat && ./gradlew test` before committing
- `docs/code-style.md` holds the house rules; `python3 scripts/check_style.py` checks names and comments on the
  lines a branch changes, and CI runs it with `ruff format --check` on the Python
- `pipeline` JVM heap is set to 4GB by default (`-Xmx4g`) to handle large whisper model loads
- Thymeleaf is used as a plain library in `web` (no Quarkiverse extension) via a hand-rolled CDI producer
- **Comment sparingly.** Do not narrate what the code already says, and do not restate a
  design decision at each site that follows it — state it once, in `docs/ROADMAP.md` or
  the PR, and let the code stand. A comment earns its place only when it records
  something the reader cannot see: an external system's behaviour, a measurement, or a
  trap that would otherwise be refactored away. Prefer one line to a block; no KDoc on a
  test whose name already says what it asserts.

## Planned work

`docs/ROADMAP.md` describes the features planned next for each module, with the files,
design, tests and gotchas for each. Pick from it rather than re-deriving the list.

## Git workflow

- Always create a feature branch from `main` before making changes — never commit directly to `main`
- Branch naming convention: `baz8080/<short-description>`
