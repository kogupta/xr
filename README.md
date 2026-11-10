# xr

xr drives resumable code reviews, plan reviews and implementation sessions through omp, Codex, Claude or zcode, plus mechanically verified chores through agy. Each session has its own run directory, saved prompts and per-turn JSON event logs. Follow-up questions resume the same conversation. The skill that tells an agent when to use xr lives in the sibling dotfiles repository at `dotfiles/home_dir/.agents/skills/xr`.

The zcode harness runs the OSS-built runtime (`~/.zcode-cli/runtime/zcode.cjs`) headlessly, the way zcode-cli does: model and thinking level ride a per-run snapshot of the personal provider config, reviews run with Edit/Write disallowed, and auth is the credential store shared with the ZCode desktop app (zcode sessions also appear in the desktop session history). It has no IDE facade wiring yet: `--ide require`/`strict` refuse, `auto` runs without IDE tools. Reviews run in the runtime's default permissive mode with Edit/Write denied via `--disallowed-tools`; git writes are forbidden by the nudge, not by tool permissions — claude's deny rules and codex's read-only sandbox are stricter.

## Commands

- `xr models --harness omp|codex|claude|zcode`: list models and thinking levels before choosing them.
- `xr start --model <harness:model> --thinking <level> --project <abs dir> <brief.md>`: start a code review.
- `xr impl`: the same session flags, with editing allowed and commits forbidden by the session instructions.
- `xr plan`: review a plan with structured verdicts and finding dispositions (below).
- `xr chore --project <abs git dir> <brief.md>`: run an agy chore; the brief must declare `## Files` and a fenced shell command under `## Acceptance`. xr checks changed-file scope, unchanged HEAD/branch and acceptance after every turn.
- `xr ask <id> <message | @file>`: continue a session.
- `xr list`, `xr status <id>` and `xr result <id>`: inspect sessions and their output.
- `xr label <id> --source <harness:model> F1=accept:verified` and `xr calib [--outcome <git repo>]`: label review findings and compare reviewers (below).

Run `xr` without arguments for the full command syntax.

## Concurrency

xr permits only one running session per harness across all projects, including reviews, plans and implementation sessions. Different harnesses may run side by side. A launch lock and a running-session check enforce this policy; separate run directories do not bypass it. There is no built-in multi-lane review fan-out or result aggregation.

Herdr can manage multiple interactive agents in terminal panes, but it does not replace xr's plan-verdict/disposition protocol, chore acceptance checks or harness-specific IDE configuration. Running xr in several panes still enforces xr's same-harness restriction.

## Install

```sh
ln -sf ~/depot/personal/local-ai-tools/tools/xr/xr ~/.local/bin/xr
```

The project is a Maven build (`pom.xml`, Java 27, no runtime dependencies), so `./mvnw package` in `tools/xr` produces `target/xr.jar`. The wrapper sets `XR_HOME` to this directory and builds on demand: when no cached jar matches the current sources, resources and `pom.xml`, it runs `./mvnw package` and copies the jar into `${XDG_CACHE_HOME:-~/.cache}/xr`, then runs `xr.Xr` from there. xr reads the templates from the classpath. It uses `XR_HOME` only to find the IdeaFacade4J launcher, so IDE runs fail with an error that names `XR_HOME` when it is unset.

## State

State lives in `${XDG_STATE_HOME:-~/.local/state}/xr`. It holds `reviews.jsonl`, the append-only event log, and `runs/<id>/` with each run's brief, prompts, overlay, turn logs and omp sessions.

## Plan review

`xr plan` reviews a plan file with a read-only reviewer. It takes the flags of `xr start` plus `--plan <abs path>`, which the reviewer reads itself. Each turn must end with a verdict: AGREE, REVISE or BLOCKED. REVISE and BLOCKED carry findings, and AGREE carries none. A malformed answer, such as a missing JSON block or AGREE with findings, exits 5 and is never read as AGREE. Codex and claude also get the verdict schema from `plan-verdict.schema.json`; omp relies on the fenced JSON block that `nudge-plan.md` asks for. agy runs chores only, so `start`, `impl` and `plan` refuse an `agy:` model.

A plan review runs until the reviewer agrees or blocks; there is no round limit. After a REVISE, xr prints the open finding ids and the next `xr ask` command. Answer with `xr ask <id> @file`, where the file has a `## Dispositions` section with one line per open finding:

```
F1: accepted - split the migration into two steps

F2: rejected - the rollback is already covered in section 4
```

Each resolution is `accepted`, `rejected` or `superseded`, and every line needs a reason. xr refuses a message with a missing, unknown or duplicate id, or with an empty reason, before any turn starts. An accepted finding with an unchanged plan file prints a warning and is not refused.

Exit codes for `xr plan` and for `xr ask` on a plan session: 0 AGREE, 3 REVISE, 4 BLOCKED, 5 malformed verdict, 1 run failed, 2 usage.

`xr verdict-check <file>` reads a saved final answer with the same rules and exits with the same codes. The cases under `src/test/resources/fixtures/verdict` cover each one.

## Review findings and calibration

A code review (`xr start`) ends with the same verdict block as a plan review, and codex and claude get the same schema. xr records it as a verdict event. A review keeps its harness exit code: a malformed or missing block prints `verdict: MALFORMED` and the review text still counts. `xr ask` on a review may carry a `## Dispositions` section; when it does, it must cover every open finding.

Evidence cites `path:line` and quotes the code there. When xr records a verdict, it checks every finding's evidence against the files and stores `evidenceCheck` on the finding: `verified` (the lines exist and each quote is near them), `quote-mismatch`, `bad-ref` (missing file or line past the end) or `no-ref`. Plan findings get the same check.

`xr label <id> --source <harness:model> F1=accept:verified F2=reject:unverified` records an agent's judgement of a review's or plan's findings; all xr traffic is agent-to-agent, so labels come from agents. `--source` names the labelling agent, and each item carries its basis: `verified` (the labeller re-checked the cited code itself), `outcome` or `unverified`. xr refuses a label whose source is the reviewer's own model, through any harness (`omp:openai-codex/gpt-6.1-sol` and `codex:gpt-6.1-sol` are the same model).

`xr calib` prints one row per reviewer (kind, harness, model, effort): findings, the evidence-check share, the orchestrator's dispositions, the independent labels and their precision once a reviewer has 30 of them, then the labels per source. An independent label has basis `verified` or `outcome` and comes from another model; `unverified` and self-graded labels are listed per source and never counted. The orchestrator's dispositions are not a precision measure either: it accepted 314 of 326 plan findings in its first month.

`xr calib --outcome <git repo>` adds the outcome check for the reviews whose project is in that repository. For each finding the orchestrator accepted, it diffs the last commit at or before the verdict against HEAD and counts the finding as an independent accept when the diff changes lines within 3 of a cited `path:line` range. No change says nothing, so the check never rejects; uncommitted changes do not count, and it runs read-only git commands only.

## Event log

`reviews.jsonl` holds one JSON object per line: `start` and `end` per turn, `verdict` per review or plan round, `dispositions` with the `xr ask` that answers a round, and `label`. Every shape xr has written still reads. A line that does not parse, or does not fit its session (a later turn with no turn-1 start, an agent turn in a chore), is skipped, and every command that reads the log prints one warning with the count and the first line numbers.

## IDE navigation

`--ide auto|require|strict|off` controls the IntelliJ facade (`idea-facade4j`) for `start`, `impl`, `plan` and `ask`. The project needs a `.mcp.json` that registers the facade. With `auto` (the default), xr wires the facade when that file exists and IntelliJ answers. With `require`, xr refuses to start without it. With `strict`, xr also takes the shell search tools away: omp gets `--tools=read` (or `read,edit,write` for impl), and claude loses Grep and Glob and keeps only the allowed Bash rules. Use `strict` for a model that keeps using grep and sed when the facade is there. Codex always keeps its shell, so `--ide strict` on codex is a usage error.

Codex gets the facade through `-c mcp_servers.idea-facade4j.*` overrides built from the project's `.mcp.json`, with the read-only facade tools for a review and the edit tools added for impl. Chores never get the facade.

## Dry run

`XR_DRY_RUN=1` makes `start`, `impl`, `plan`, `chore` and `ask` print the command they would run, one `argv:` line per element and a `cwd:` line, then exit 0. It starts no process and appends no event.
