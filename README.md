# xr

xr drives one omp reviewer session, or one agy chore, from one-shot shell calls. Each review is a stateful session with its own run directory, so follow-up questions resume the same conversation, and every turn is kept as an omp or agy JSON event log. The Claude skill that tells the agent when to use it lives in `dotfiles/home_dir/.agents/skills/xr`.

## Install

```sh
ln -sf ~/depot/personal/local-ai-tools/tools/xr/xr ~/.local/bin/xr
```

The wrapper sets `XR_HOME` to this directory and runs `Xr.java` with the source launcher. The nudge templates are read from `XR_HOME`, so `start`, `impl` and `chore` fail with an error that names `XR_HOME` when it is unset.

## State

State lives in `${XDG_STATE_HOME:-~/.local/state}/xr`. It holds `reviews.jsonl`, the append-only event log, and `runs/<id>/` with each run's brief, prompts, overlay, turn logs and omp sessions.

## Migration

Before any command except usage, xr looks for the state of an older install in `~/depot/personal/dotfiles/home_dir/.claude/skills/xreview/state`, then `~/.claude/skills/xreview/state`. Set `XR_LEGACY_STATE` to check one path only, which the tests use. If it finds one, it moves `runs/` and `reviews.jsonl` into the new state directory, rewrites the old paths inside `reviews.jsonl`, writes the old path to `migrated-from`, and prints `xr: migrated state from <old> to <new>` to stderr. It runs once: a `migrated-from` marker stops it. It never merges. If the new `reviews.jsonl` already has events and there is no marker, xr stops with an error that names both paths.

## Dry run

`XR_DRY_RUN=1` makes `start`, `impl`, `chore` and `ask` print the command they would run, one `argv:` line per element and a `cwd:` line, then exit 0. It starts no process and appends no event.
