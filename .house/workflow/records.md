# Records: follow-ups and decisions

Work that is found but not done, and choices that bind later work, are written where the next
session will find them: follow-ups in GitHub issues, decisions in `notes/`. Not in a reply, which
scrolls away.

## Follow-ups

1. **Work found and not done is a GitHub issue** in the repo it belongs to, opened before the
   session ends. Not a list in a reply, a roadmap file or a handoff note. A change to the house
   style is an issue in house-style-rollout.
2. **The title is the thing to do or the question**, in plain words. The body says what was found,
   the evidence, and what done looks like.
3. **Labels are the same in every repo:**
   - `bug`: something is wrong now.
   - `decision`: only Barry can choose. The body asks as `writing.md` says.
   - `owner-action`: only Barry can do it (an account, DNS, billing, a judgment, a step on his
     Mac). The body gives the steps.
   - `later`: agreed, not now. The body says what brings it back, and a date goes in the title.
   - No label: agreed work an agent can pick up.

   A repo may add labels its own tools use (`ci-m5m`, `data-check`); its CLAUDE.md lists them.
4. **Findings and measurements are comments on the issue they came from.**
5. **The PR that finishes an issue says `Closes #N`.** An issue that is dropped is closed as not
   planned, with a line saying why.
6. **A handoff note holds only the state of work in progress**, with links to its issues. It never
   carries a to-do list.

## Decisions

1. **A decision that binds later work goes in `notes/`**, in the file for its topic, under a heading
   with its name and date: `### The scale grew an E (2026-08-29)`.
2. **The section says what was decided and who decided**: measured, or Barry and the date. It gives
   the numbers, the alternatives turned down with their numbers, and what would reopen it.
3. **CLAUDE.md indexes them in a "Settled" list**: one row each, one sentence and a link. The reasons
   stay in the note, or the list becomes the thing it exists to replace. This binds new rows; old
   rows are trimmed when touched.
4. **A settled decision reopens only with new evidence that answers the numbers that closed it.**
   The outcome is a new dated section. The old one stays, or moves to `notes/archive/` unedited
   under a line naming what replaced it, and the row points at the new section.
5. **A small decision with no lasting effect can live on its closed issue alone.**
