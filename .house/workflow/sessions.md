# Sessions: where work runs and what needs a yes

## Cloud and Mac

1. **`CLAUDE_CODE_REMOTE=true` means a cloud container.** Barry's Mac has what it lacks: LM Studio,
   the NAS, real browsers, signed-in CLIs, and the data folders. A step that needs one is
   not faked: its test skips with the command to run (practice, Tests 5), and the reply names that
   command. The repo's CLAUDE.md lists its Mac-only steps.
2. **A repo whose tests need a data checkout fetches it in a session-start hook** that does nothing
   outside the cloud.
3. **On the Mac, Barry's checkouts under `~/Code` are his.** Admin sites and jobs run from them.
   Never switch branch, stash, pull, reset, commit or push there: work in a `git worktree` beside
   it, and remove it afterwards. Don't install his scheduled jobs on another machine.

## Long commands

4. **A foreground command blocks Barry's messages.** Anything that may take more than about 2
   minutes runs in the background after a one-line note saying what it is, and is checked in short
   looks. A foreground test run gets `timeout 120`.

## What needs a yes

5. **Ask first, with the exact command, and run it only on Barry's yes in this session:**
   - a deploy to a live site;
   - deleting or replacing data: a release, a data folder, an admin or production record;
   - a push to a data repo;
   - a flag that overrides a safety check (`--allow-removal`, `--force`, `--clobber`);
   - a setting that turns something on (`DEPLOY_ENABLED`, `ALLOW_INDEXING`).

   A step the repo's CLAUDE.md lists as part of shipping is already agreed. Merging a PR is
   Barry's: a session never merges.
