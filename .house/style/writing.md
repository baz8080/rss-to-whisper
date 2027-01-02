# Writing: prose, punctuation and words

These rules cover everything written in words: site copy, code comments, notes and docs, commit
messages, PR and issue bodies, and replies in a session.

## Punctuation

**No em dashes.** The house dash is a spaced hyphen - like this one. Where a sentence reads better
without one, write it out: "which is", "because", a colon, or two sentences. En dashes go the same
way outside a numeric range, where an en dash between two numbers is fine. Don't use two hyphens as
a dash either.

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

- Plain words. Say what a thing does, not how good it is.
- **Copy on a site or in an app is friendly too.** Talk to the reader as you would in person, and
  use contractions. Legal pages stay formal. Code comments, notes, docs and commit messages stay
  dry.
- Write for Barry reading on a phone: the answer first, then the detail.
- Name things as a person would say them, not as the code names them, in anything a person reads
  outside the code.

## Words that read as written by a machine

Anything a person reads should sound like a person said it: page text, admin text, hints,
emails, docs and code comments alike. Read each new line aloud. If you wouldn't say it across a
table, rewrite it. These are the habits that give it away, with made-up examples.

1. **Help that explains how it works.** A hint says what a thing is for, in a few words.
   "Tags set here apply to each item, unless an item has tags of its own, in which case those
   are used." → "Tags for all their items."
2. **Long chains.** One idea per sentence. Split ", and", ", so", ", which", "once", "until" and
   "while" chains into short sentences, or cut what the reader doesn't need.
   "The list refreshes each night, so new items appear by themselves, and old ones drop off once
   they expire." → "The list refreshes each night."
3. **Roundabout verbs.** Use the plain verb. "stands in for" → "replaces"; "holds for" →
   "applies to"; "goes by" → "uses"; "leads" → "comes first"; "falls where" → "is on".
4. **The code's names.** Say what a person calls it: "holidays", not "calendar events"; "the
   photo page", not "the grid"; "the item's page", not "the detail view".
5. **Padding and tidy endings.** Cut "by itself", "either way", "just", "simply", "straight",
   "nowhere else", "as needed", and a closing line that sums up what was just said.
6. **Possessive stacks and asides.** "the homepage's row's link" → "the link under the homepage
   row". Put a bracketed aside in its own sentence, or cut it.
7. **Comments that retell the code.** A comment gives the reason in one short line, or isn't
   there. If it needs two clauses to say what the line does, the line needs a better name.

## Decisions for Barry

Barry often works from a phone. A decision only he can make is asked with numbered options, a
recommendation, and what to reply. Don't leave a decision buried in the middle of a long reply.
