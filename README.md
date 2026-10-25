# xr

xr drives one omp reviewer session, or one agy chore, from one-shot shell calls. Each review is a stateful session with its own run directory, so follow-up questions resume the same conversation, and every turn is kept as an omp or agy JSON event log. The Claude skill that tells the agent when to use it lives in `dotfiles/home_dir/.agents/skills/xr`.

## Install

```sh
ln -sf ~/depot/personal/local-ai-tools/tools/xr/xr ~/.local/bin/xr
```

The wrapper sets `XR_HOME` to this directory, compiles the sources once per source version into `${XDG_CACHE_HOME:-~/.cache}/xr`, and runs `xr.Xr` from there. The nudge templates are read from `XR_HOME`, so `start`, `impl` and `chore` fail with an error that names `XR_HOME` when it is unset.

## State

State lives in `${XDG_STATE_HOME:-~/.local/state}/xr`. It holds `reviews.jsonl`, the append-only event log, and `runs/<id>/` with each run's brief, prompts, overlay, turn logs and omp sessions.

## Plan review

`xr plan` reviews a plan file with a read-only reviewer. It takes the flags of `xr start` plus `--plan <abs path>`, which the reviewer reads itself, and `--no-loop` or `--max-rounds N` (default 5). Each turn must end with a verdict: AGREE, REVISE or BLOCKED. REVISE and BLOCKED carry findings, and AGREE carries none. A malformed answer, such as a missing JSON block or AGREE with findings, exits 5 and is never read as AGREE. Codex and claude also get the verdict schema from `plan-verdict.schema.json`; omp and agy rely on the fenced JSON block that `nudge-plan.md` asks for.

The loop is on by default. After a REVISE, xr prints the open finding ids and the next `xr ask` command. Answer with `xr ask <id> @file`, where the file has a `## Dispositions` section with one line per open finding:

```
F1: accepted - split the migration into two steps

F2: rejected - the rollback is already covered in section 4
```

Each resolution is `accepted`, `rejected` or `superseded`, and every line needs a reason. xr refuses a message with a missing, unknown or duplicate id, or with an empty reason, before any turn starts. An accepted finding with an unchanged plan file prints a warning and is not refused.

Exit codes for `xr plan` and for `xr ask` on a plan session: 0 AGREE, 3 REVISE, 4 BLOCKED, 5 malformed verdict, 6 REVISE at the round limit, 1 run failed, 2 usage.

`xr verdict-check <file>` reads a saved final answer with the same rules and exits with the same codes. The cases under `fixtures/verdict` cover each one.

## Dry run

`XR_DRY_RUN=1` makes `start`, `impl`, `plan`, `chore` and `ask` print the command they would run, one `argv:` line per element and a `cwd:` line, then exit 0. It starts no process and appends no event.
