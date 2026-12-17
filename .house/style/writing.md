# Writing: prose, punctuation and words

These rules cover everything written in words: site copy, code comments, notes and docs, commit
messages, PR and issue bodies, and replies in a session.

## Punctuation

**No em dashes.** The house dash is a spaced hyphen - like this one. Where a sentence reads better
without one, write it out: "which is", "because", a colon, or two sentences. En dashes go the same
way outside a numeric range, where an en dash between two numbers is fine.

This binds new prose. It is not a licence for a bulk rewrite: fix old dashes on lines you are
already editing. Recorded data (samples, fixtures captured from a real source, evaluation sets) is
**never** re-punctuated: changing a character there changes what was recorded.

## Line breaks

Commit messages, PR and issue bodies, and replies in a session are never hard-wrapped: each
paragraph is one line, and the reader's screen does the wrapping. Break lines only between
paragraphs and list items, and inside code blocks. A commit's first line is still a short summary.
Files in a repo (docs, comments, these pages) follow the repo's line length instead.

## Commit messages

The first line says what the commit does, as an instruction: "Add a privacy page", "Keep an
unlifted notice up until the feed lifts it". It starts with a capital letter (or a file or tool
name as written), has no full stop, and is about 72 characters at most, so it reads whole in
`git log --oneline` and on a phone. Name the change, not the activity: never "Fix bug", "Updates"
or "WIP". An area and a colon may lead where they help ("CI: read-only token", "Notes: ..."), but
no type prefix (`feat:`, `fix:`). The body, when there is one, says why: the measurement, the
alternative turned down, the issue it closes.

## Tone

- Plain, dry words. Say what a thing does, not how good it is.
- Write for Barry reading on a phone: the answer first, then the detail.
- Name things as a person would say them, not as the code names them, in anything a person reads
  outside the code.

## Decisions for Barry

Barry often works from a phone. A decision only he can make is asked with numbered options, a
recommendation, and what to reply. Don't leave a decision buried in the middle of a long reply.
