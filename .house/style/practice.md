# How code behaves: tests, data, secrets and time

These hold in every repo and every language. They write down what most of the repos already do.
Code that breaks one is fixed when a change touches it (see "Changing existing code" in
`general.md`), not in a sweep.

## Tests

1. **Tests never reach the real network.** Fake the service on 127.0.0.1 or patch the client.
   Where the test runner allows it, make an outside call fail inside tests rather than trusting
   every test to avoid one.
2. **A bug fix comes with a test that fails without the fix**, and new behaviour comes with a test
   of what it does. If a test checks a guarantee ("leaves no partial file", "keeps the old copy"),
   make sure it fails when the code breaks that guarantee. Break the code once to see it fail, and
   say so in the PR.
3. **An invariant the repo's CLAUDE.md states is held by a named test.** When a guard test fails,
   find out why before changing it: a failing guard is usually the guard working.
4. **Recorded output stays as served.** A fixture captured from a source is never edited by hand. A
   golden file is regenerated with its command, its diff read, and committed with the change that
   moved it. Fixtures about people are made up, never real people.
5. **A test that needs data or a tool it doesn't have skips, and its message says how to run it.**
   CI installs what the tests need, so nothing skips there.
6. **Code never asks whether it's being tested.** No `NODE_TEST_CONTEXT`, `PYTEST_CURRENT_TEST` or
   "are we in a test" flag outside the tests. A test passes in what it needs to change. The real
   value is set where the program starts.

## Outside data

Feeds, scraped pages and APIs fail, return half an answer, or change shape without notice.

1. **Every outside call has a timeout**, set where the call is made: about 15 seconds for an API,
   longer for a bulk download.
2. **Retry only what may pass next time**: network errors, 5xx and 429. A few tries, with backoff,
   honouring `Retry-After`. Never retry another 4xx.
3. **A failed, partial or malformed fetch never replaces good data.** Refuse to write, keep the last
   good copy, and report it.
4. **Check what was fetched before it is published**: counts against what the source says, the
   fields that must be there, the shape. Refuse or report drift rather than publish it.
5. **Readers see how old the data is**, not a guessed cause. Where the repo uses statusui, its
   freshness helper does this.
6. **No silent failures.** An error is reported with what failed. An empty `except` or `catch` needs
   a comment saying why nothing is lost. A scheduled job exits non-zero when it did not do its job.

## Stored data

1. **The repo's CLAUDE.md says where its data lives**: the folder or service, the flag and variable
   that point at it, what is committed and what is generated, and who pushes it. Data kept in git
   is its own repo, cloned beside the code as `~/Code/<name>-data`. New code takes `--data-dir`,
   then `<NAME>_DATA_DIR`, then that default; a service on the Pi or NAS sets the path in its unit
   and stops with a message when it is unset. Existing flags and variables keep their names.
2. **Data stays in the code repo only when it changes by PR like code** (reference tables, eval
   sets, fixtures), or is a small cache derived from a source kept elsewhere. Private details about
   a person (contact notes, anything they can ask to have deleted) never go in git or an
   append-only log.
3. **Tests point the data path at a temporary folder before the code reads it.**
4. **A recorded log is appended to, never rewritten**: one JSON object per line, keys sorted. A
   reader skips a torn last line. A wrong parse is fixed in code and the derived data rebuilt,
   never fixed in the log.
5. **Derived data has a rebuild command and is never edited by hand.** CLAUDE.md names the source
   of truth. Where a store is the only copy, a schema change only adds (a nullable column, a
   table), and anything that rewrites rows keeps the old copy.
6. **A file another process reads, or the next run starts from, is written whole or not at all**:
   a temporary file in the same folder, then a rename over the old one (`os.replace`,
   `fs.renameSync`, `Files.move` with `ATOMIC_MOVE`). On the Pi and NAS, fsync the file and its
   folder. Writes that belong together are one transaction, or one rename. Build output and
   committed files may be written plainly. Each repo has one helper for this, named in its
   `docs/code-style.md`.

## Secrets

1. **No secret is committed**: API keys, tokens, passwords, signing keys, or a file that holds
   them (`.env`, `.dev.vars`). Locally a secret lives in the Keychain or a git-ignored file; in CI,
   in a GitHub secret. `.gitignore` lists the repo's secret files, and the repo's CLAUDE.md names
   its secrets so a session knows one on sight.
2. **A secret that was pushed is revoked and replaced**, even after the commit is removed: clones,
   forks and caches keep it.

## Shell scripts

1. **A script stops at the first failure.** A bash script starts `#!/usr/bin/env bash` and
   `set -euo pipefail`; a POSIX `sh` script (one that must run where bash may not be, such as on
   the Pi) starts `set -eu`. A script that leaves a flag out says why in a comment beside the
   `set` line, as a hook that must never block an edit does.
2. **A changed script passes shellcheck.** Fix what it finds, or silence one finding on its own
   line (`# shellcheck disable=SC2086`) with the reason beside it.

## Dates and times

1. **Store instants in UTC, as ISO 8601 strings ending in `Z`.** Never store a local time without
   its offset.
2. **Create times zone-aware**: `datetime.now(UTC)` in Python, `Instant` in Kotlin, `toISOString()`
   in JS. Never a naive `datetime.now()`.
3. **Convert to a local time zone only to show a time, or to work out which day it falls on.** Some
   sites only make sense in Irish time, such as a status page for an Irish service. Those always
   use Europe/Dublin, even if the server or the reader is somewhere else. A project anyone can run
   uses the time zone of the machine it runs on. A day starts at midnight in that zone. Store that
   moment in UTC. Never subtract two local times: if the clocks changed in between, the answer is
   an hour out.
4. **A source's local times are converted to UTC on the way in.** A time in the hour a clock change
   doubles or skips is flagged, and the raw string kept.
5. **A date with no time stays a date** (`2026-08-01`). Don't turn it into midnight in some zone,
   where it can move a day.
6. **"Now" is passed in**, as a parameter or a `--now` flag, so a build can be reproduced and a test
   pins the clock without patching the clock library. **One clock:** the time is read in two
   places only: where the program starts, and a parameter's default (`now = new Date()`).
   Everything else is handed `now`, as a date, or a `clock`, and uses only that.
7. **Turn a saved time into a date object when you read it**, not where you use it.
