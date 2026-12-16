# How code behaves: tests, outside data and time

These hold in every repo and every language. They write down what most of the repos already do.
Code that breaks one is fixed when a change touches it (see "Changing existing code" in
`general.md`), not in a sweep.

## Tests

1. **Tests never reach the real network.** Fake the service on 127.0.0.1 or patch the client.
   Where the test runner allows it, make an outside call fail inside tests rather than trusting
   every test to avoid one.
2. **A bug fix comes with a test that fails without the fix**, and new behaviour comes with a test
   of what it does.
3. **An invariant the repo's CLAUDE.md states is held by a named test.** When a guard test fails,
   find out why before changing it: a failing guard is usually the guard working.
4. **Recorded output stays as served.** A fixture captured from a source is never edited by hand. A
   golden file is regenerated with its command, its diff read, and committed with the change that
   moved it. Fixtures about people are made up, never real people.
5. **A test that needs data or a tool it doesn't have skips, and its message says how to run it.**
   CI installs what the tests need, so nothing skips there.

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

## Dates and times

1. **Store instants in UTC, as ISO 8601 strings ending in `Z`.** Never store a local time without
   its offset.
2. **Create times zone-aware**: `datetime.now(UTC)` in Python, `Instant` in Kotlin, `toISOString()`
   in JS. Never a naive `datetime.now()`.
3. **Convert to Europe/Dublin only to show a time or to cut days.** A day starts at Dublin midnight,
   held as a UTC instant. Never subtract two Dublin wall-clock times: a clock change makes the
   answer an hour out.
4. **A source's local times are converted to UTC on the way in.** A time in the hour a clock change
   doubles or skips is flagged, and the raw string kept.
5. **A date with no time stays a date** (`2026-08-01`). Don't turn it into midnight in some zone,
   where it can move a day.
6. **"Now" is passed in**, as a parameter or a `--now` flag, so a build can be reproduced and a test
   pins the clock without patching the clock library.
