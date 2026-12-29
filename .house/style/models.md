# Models: local, Claude and speech

For repos that call a model. These rules add to `practice.md`; where they differ, as on timeouts,
this page wins for model calls.

## Billing

1. **What starts a job decides how it is billed.** A job started by a clock or an event (cron,
   launchd, CI, a Worker) uses a local model or the API with a key of its own, never the
   subscription. If the API can't answer, the job skips, reports and exits non-zero: it never
   falls back to `claude -p`. A job a person starts (a button, a command, a batch they then leave
   running) uses the subscription through `claude -p`. A repo whose person-started jobs use the
   API says so as an owner's rule with the reason: a feature only the API has (server web search,
   batches), or an API allowance spent first. The weekly sweep in `workflow/records.md` is the only
   scheduled job that uses the subscription. It runs as a Claude Code thread, not from the repo's
   own code.
2. **Never read `ANTHROPIC_API_KEY`**: set in a shell, it would also bill Claude Code to the key.
   The key is in a variable named for the repo or its package (`LOCAL_GIFTS_ANTHROPIC_KEY`,
   `DNN_ANTHROPIC_KEY`), kept in the Keychain or a CI secret. Existing names stay.
3. **A `claude -p` call is headless and bare**: no tools, no settings, no MCP servers, no saved
   session, run in an empty folder, with every `ANTHROPIC_*` and `CLAUDE*` variable removed except
   the sign-in.
4. **API spend is logged per call, and capped before an unattended job or a batch spends it.**
   Running out is reported, never silent.

## Calls and records

5. **Each model id is written once in the repo**, as a constant with an environment override, with
   its prices beside it and the date they were checked. Changing a model is its own PR, checked
   against the repo's eval.
6. **Each prompt has a version**: a number bumped when it changes, or a hash of its text. The
   version and the model are part of any cache key, and are recorded with every output, along with
   the effort and whether it came from the API, the CLI or a local model.
7. **Model calls have their own timeout**, set at the call and sized to the longest reply: minutes,
   not the 15 seconds of an ordinary API call. API replies are streamed.
8. **Tests fake every model call.** A guard that applies to every test fails any test that reaches
   the real API, `claude -p` or a local model server.
9. **Bulk reading goes to a local model or fixed rules where an eval shows the quality holds.**
