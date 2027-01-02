# How code reads: rules for every language

The aim is code that reads as though a careful person wrote it, reached in small PRs that each
provably change only what they say. These rules hold in every repo and every language. A page
for each of the repo's languages (listed in `.house/CLAUDE.md`) adds what is particular to that
language, and the repo's own `docs/code-style.md` adds what is particular to that repo.

A repo page may add rules. It may change a rule here only by naming its page and number and giving
the reason, as an owner's rule ("Owner's rule, general 1: coordinates may be `x`, `y` and `z`").
Several pages number their rules, so "rule 1" alone is ambiguous. A change that would suit
every repo goes to the house-style repo instead.

## The rules

1. **Names say what a thing is.** No one-letter names, except:
   - inside a comprehension, lambda or callback short enough to read at a glance
     (`[outage.id for outage in outages]` is best; `.map((x) => x.id)` is fine);
   - an `i`, `j` or `k` loop counter, or the counter of a classic `for (let n = 2; ...; n++)`
     loop in any letter, and `_` for a value nobody reads;
   - a framework's own short name where the framework uses it everywhere (`c` for Hono's request
     context), listed in the repo's `docs/code-style.md` and in the house-style repo's list of
     repos (`style.allow`), which is what the shared style check reads.

   An error is `error` (or `err` in JS), never `e`. Two-letter codes break the same rule, in
   variables, strings and test fixtures alike: `fixtures`, not `fx`; `"test-open-graph"`, not
   `"fx-og"`. Short words that are the word itself (`db`, `id`, `ts`, `tz`, `km`), pairs whose
   meaning is the pair (`lo, hi`, `x0, y1`) and plane coordinates (`x`, `y`, `z`) are fine. A
   function is named for what it returns or does: `format_price`, `isListed`, not `money`, `ok`.
   See "Names" below for more.
2. **Fields have names, not positions.** `record.minutes_lost`, not `record[10]`. Unpack a pair
   (`start, end = interval`) or give a row a named type. `[0]` and `[-1]` for first and last are
   fine. Give values that are always passed together a named type too. If a function's list of
   arguments gets long, a type is probably missing.
3. **One name, one job.** Before writing a small helper (escaping HTML, dates, a URL's host, "is
   this a plain object"), look in the repo's shared helpers, listed in its `docs/code-style.md`.
   When two modules need the same helper, give it one home. Two helpers with one name must do
   the same thing; if they don't, rename one. A name keeps one meaning in a file too. If `record`
   is the maker's record, the function that saves it isn't `record` as well. A flag isn't
   `is_known` beside a list called `known`.
4. **A function fits a screen**, about 50 lines. Pull steps out under names that read as an
   outline of the function they came from. **A function's inputs are its arguments.** A function
   written inside another reads the outer one's names, and the reader has to go and find them.
   Keep a function written inside another to a few lines. A longer one moves to the top of the file
   and takes what it needs as arguments. A function whose job is to build other functions does
   nothing but wire them together. It fits a screen too. **A function returns what it made.** Don't
   hand it a list or a dict to fill in: the call doesn't show that it changes. A method may change its
   own object.
5. **One thing per line.** The formatter owns layout. Don't pack logic into one long expression
   to keep it short; a few named steps read better. A conditional expression goes one level deep
   at most. Don't put an `and` (`&&`) in either of its two results. If you need one, write a
   function that returns early and names each part. `javascript.md` has an example. `a and b` is
   fine on its own or as the condition. So is a fallback in a result (`name or "none"`).
   Use a short regex to check for several values at once, like `^(yes|no|on|off)$`. Don't write
   longer code to avoid it. To check for one piece of fixed text, use a plain check (`==`, "starts
   with", "ends with"). If a regex in a condition is hard to read, use plain checks or give it a
   name that says what it looks for. Lookaheads, anchors inside groups and several patterns in one
   are usually hard to read. `javascript.md` has examples.
6. **Comments give the reason, in a line or two.** See "Comments" below.
7. **No dead code**, stale comments or commented-out code. Git keeps it.
8. **A special value never stands for a state.** No `-1` for "couldn't be read", and no list with
   one empty item for "yes". `None` or `undefined` may mean "there isn't one", and nothing else: not
   "nothing was saved" or "someone else has it". Return a named field, or one of a fixed list of
   states. A true or false result is named for what true means: `was_claimed`, `is_round_over`.
9. **One choice is one value.** Pass a mode as one value, not as several true or false flags that
   can't all be true. Use an enum or a sealed type in Kotlin and Java, an enum in Python, and one of
   a fixed list of strings in JavaScript and TypeScript.

## Names

These add to rule 1. They come from names Barry stumbled over in review.

- **An everyday word isn't a name.** `thing`, `got`, `have`, `left`, `made`, `seen` and `theirs`
  make a line read like a sentence, but they don't say what they hold. Write `shop_products`,
  `lists_with_entries`, `reason_left_for_owner`.
- **Say which one.** Write `change_request`, `request_key` and `ticked_ids`, not `item`, `key` and
  `ids`. A short name is fine for a few lines where it can only mean one thing. Arguments get
  the full name, even in a short function.
- **A function's name says what it does.** `finish_yes` could mean anything.
  `email_and_mark_agreed` gives both steps, in order.
- **A flag says a plain fact about the thing.** An event that Barry has to deal with has
  `requires_action`, not `is_bad`. A job that didn't run has `missed_last_night`, not
  `did_not_run`. Don't start one with `did`.
- **Name things for what they are, not what they lack.** A list called `without_a_job` leads to
  "not in without a job". Call it `started_by_hand`. A function that may find a problem is
  `any_problem`, not `reason_not_to_ask`.
- **A field says what it holds:** `status`, not `text`. `schedule`, not `when`. A pair of times is
  `last_at` and `next_at`, not `at` and `next`.
- **`problem`, never `trouble`.** It's the message about what went wrong. The exception is `error`.
- **A word means one thing in a repo.** If people write notes in the app, don't also use
  `note` to mean saving an event. The repo's `docs/code-style.md` lists words like that.

## Comments

Comment sparingly. Say **why**, not what: never a paraphrase of the line below, a heading for an
obviously named block, or an explanation of a standard flag. A comment earns its place only when
it records something the reader cannot see: an external system's behaviour, a measurement, a
dependency nothing else records, a reason the obvious approach was rejected, or a trap that would
otherwise be refactored away.

- If a comment has to say what a name means, the name is wrong. Rename it. Where the language has
  types, what a field holds is written once, on its type.
- One line where one will do. Reasoning that needs a paragraph goes in the commit message, the PR
  or the repo's notes, not above the line.
- A doc comment (a docstring, KDoc or JSDoc block) says what the thing is for, in eight lines at
  most. Lines that describe what it takes, returns or raises (`@param`, `@returns`) don't count. A
  comment or docstring that opens a file can be longer.
- State a settled decision once, in the notes or the PR, not at each site that follows it.
- Who, when, and PR or issue numbers go in the commit message, never the code.
- A rule Barry chose on purpose stays as a plain sentence, "Owner's rule: ...", so nobody undoes it.
- No docstring on a test whose name already says what it asserts, and none on a function whose
  name and signature already say it.

## Changing existing code

- Tidy the code a change touches, not the whole file, unless a sweep was agreed. When a fix
  touches lines that break general 1, fix those lines in the same PR and offer the rest of the file
  as its own PR.
- A changed line is a new line to the style check, so renaming a name there means renaming every
  use of it.
- One kind of change per PR: format only, move only, rename only, or behaviour. Never mix a move
  with an edit.
- A move PR doesn't change the code it moves, even to fix a stale comment, a vague name or a line
  the style check has a note on. Open one follow-up issue or PR for those, and link it from the move
  PR. If the style check refuses something, such as a one-letter name, fix that first in its own PR.
- A move or rename PR says how it was proved safe: an AST comparison before and after (with
  names blanked for a rename, per statement for a move), then the affected test suites, with any
  data checkout the repo's CLAUDE.md says they need.
- Neither check catches a wrong name. List each old name with its new one in a rename PR. Before the
  PR is ready, check each new name against the line that sets it, and make sure it says what the value
  is. `for conn in COLUMNS` passes every test, but `conn` holds a column.
- Some repos hold a copy of another repo's code. The `docs/code-style.md` in each repo lists the
  files and the other repo. When you fix a bug in one copy, look for it in the other. If it's there
  too, open an issue in that repo.
- Formatting-only commits go in `.git-blame-ignore-revs`. Run
  `git config blame.ignoreRevsFile .git-blame-ignore-revs` once per clone so `git blame` skips them.

## What enforces it

- The formatter for each language, checked in CI.
- The edit hook, `.house/after_edit.py`, which formats each file Claude edits and runs the style
  check on it. It uses the repo's own ruff or Prettier, and `ktlint` where it is installed. It
  leaves Java to `./gradlew spotlessApply`.
- The shared style check, `.house/style_check.py`, which reads only the lines a branch adds or
  changes, in Python, JavaScript, TypeScript, Kotlin, HTML and CSS. It refuses one-letter names and
  two-letter codes (rule 1). In Python that includes an attribute set on `self` or `cls`. It refuses
  em dashes in comments, and comments that name a person and a date or cite an issue or PR. It
  refuses new names the Names section rules out: `trouble`, `is_bad`, a name that starts with `did`,
  and a two-word name that starts with `not`. In JavaScript it refuses a line of HTML past 160
  characters, outside tests. It prints a note for a comment longer than three lines, a doc comment
  longer than eight, and two hyphens used as a dash in a comment. A note counts as a finding only
  when the check is run on named files, which is how the edit hook runs it. The list of repos can
  turn on two more checks for a repo: no em dashes and no en dashes. They cover every changed line in
  every text file. The check also runs shellcheck on each shell script the branch changes
  (practice.md, Shell scripts). It exits 1 on findings and 2 when it could not look. Base:
  `--base HEAD^1` (the merge's first parent) in a PR's CI run, else the merge-base with the newer
  of `main` and `origin/main`. Every repo's CI runs it. A name a repo may use on purpose (a
  framework's short name) is allowed in the house-style repo's list of repos, not in the code.
- A repo's own style check, only for a rule the shared one can't check, such as one that needs a
  JavaScript parser. The list of repos gives the reason.
- Review: `/simplify` against these pages in every review round (see `workflow/pull-requests.md`).
  It catches what the check cannot: function length, a vague name, a missed shared helper.
