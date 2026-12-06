# xr

xr drives resumable code reviews, plan reviews and implementation sessions through omp, Codex, Claude or zcode, plus implementation sessions and mechanically verified chores through agy. Each session has its own run directory, saved prompts and per-turn JSON event logs. Follow-up questions resume the same conversation. Every turn runs as a transient systemd user unit and ends with one JSON envelope, so an orchestrator can launch turns detached, wait for them, and answer a worker's questions. The skill that tells an agent when to use xr lives in the sibling dotfiles repository at `dotfiles/home_dir/.agents/skills/xr`.

The zcode harness runs the OSS-built runtime (`~/.zcode-cli/runtime/zcode.cjs`) headlessly, the way zcode-cli does: model and thinking level ride a per-run snapshot of the personal provider config, reviews run with Edit/Write disallowed, and auth is the credential store shared with the ZCode desktop app (zcode sessions also appear in the desktop session history). It has no IDE facade wiring yet: `--ide require`/`strict` refuse, `auto` runs without IDE tools. Reviews run in the runtime's default permissive mode with Edit/Write denied via `--disallowed-tools`; git writes are forbidden by the nudge, not by tool permissions — claude's deny rules and codex's read-only sandbox are stricter.

The agy harness supports `xr impl --model agy:gemini-4-neon --thinking medium` and `agy:gemini-4-hydrogen --thinking high`. The session catalog groups effort-suffixed ids into base models and thinking levels; ids without an effort suffix remain available to chores only. agy refuses reviews, plan reviews, `--access full`, and `--ide require`/`strict`; `--ide auto` runs without IDE tools. Its first prompt starts with the nudge, its envelope comes from the last fenced JSON block, and follow-ups use `--conversation <id>`. Detached launches, wait, ask, reply, cancel and recover use the same session lifecycle as the other harnesses.

## Commands

- `xr models --harness omp|codex|claude|zcode|agy`: list models and thinking levels before choosing them.
- `xr start --model <harness:model> --thinking <level> --project <abs dir> <brief.md>`: start a code review.
- `xr impl [--access edit|full]`: the same session flags, with editing allowed. With `--access edit` (the default) the session instructions forbid commits; with `--access full` the session may run any command and commit on the current branch (below).
- `xr plan`: review a plan with structured verdicts and finding dispositions (below).
- `xr chore --project <abs git dir> <brief.md>`: run an agy chore; the brief must declare `## Files` and a fenced shell command under `## Acceptance`. xr checks changed-file scope, unchanged HEAD/branch and acceptance after every turn that ends done.
- `xr ask <id> <message | @file>`: continue a session whose latest turn is terminal.
- `xr reply <id> [--turn N] Q1="..." Q2=@file`: answer the questions the latest turn asked, and resume the session with the answers.
- `xr wait <id>[:<turn>]... [--for end|attention] [--any|--all] [--timeout 45m] [--json]`: block until turns settle.
- `xr cancel <id>`: stop the latest turn.
- `xr recover [--finish <id> | --resume <id>]`: record lost turns and list what to continue; finish or resume one.
- `xr list [--json [--orchestrator <claude session id>] [--owner <owner>] [--attention]]`, `xr status <id>`, `xr result <id>` and `xr tail <id> [--limit N]`: inspect sessions and their output.
- `xr profiles [--json]`: the named model and thinking bundles, with what `xr calib` knows of each (below); `--profile <name>` on `start`, `impl`, `plan`, `chore` and `ask` stands for `--model` and `--thinking`.
- `xr record --harness cc-subagent --model <id> --thinking <level> --kind review|plan|impl --project <abs dir> <report | ->`: record a Claude Code subagent's final report as a session.
- `xr template handoff|advisor [--title <t>] | xr template subagent --kind review|plan|impl [--plan <abs file>] [--title <t>]`: print a brief template.
- `xr label <id> --source <harness:model> F1=accept:verified` and `xr calib [--outcome <git repo>]`: label review findings and compare reviewers (below).
- `xr envelope-check <file | -> --kind plan|review|impl|chore`: check a saved final answer, or one on stdin.
- `xr plan-check <file> [--write]`: validate a plan and print its critical path, makespan, cost against budget, parallel waves and per-task earliest start, finish and slack; `--write` replaces or appends `## Schedule`.
- `xr health [--days 7] [--json]`, `xr friction add --kind <k> --detail <text> [--session <id>]` and `xr friction resolve <fingerprint> --commit <sha> [--note <text>]`: what went wrong in and around xr, and the fixes (below).

The launching verbs (`start`, `impl`, `plan`, `chore`, `ask`, `reply`, `recover --resume`) take `--detach`, which returns at once with a receipt, `--json`, which prints the receipt as `{id, turn, unit, state, next}` (`next` is the command to run next, normally `xr wait <id>:<turn>`), and `--idem <key>` (below). `ask`, `reply` and `recover --resume` also take `--reset-breaker`. Run `xr` without arguments for the full command syntax.

## Orchestrator ownership

Set `XR_OWNER` to an opaque session identity when launching to create an owned session at generation 1. `XR_LINEAGE` optionally sets an immutable workflow identity (default: the initial owner); `XR_GENERATION`, if supplied on a launch, must be 1. Owned sessions require both `XR_OWNER` and the current `XR_GENERATION` on `ask`, `reply`, `cancel`, `recover --resume`, `recover --finish`, and `label`. Unowned and historical Claude sessions retain their previous behavior. `CLAUDE_CODE_SESSION_ID` and `--orchestrator` retain their Claude-specific meaning; they do not confer neutral ownership.

`xr list --json --owner "$owner"` filters by current owner and exposes `owner`, `generation`, `lineage`, and `pendingTransfer` for every session. A pending transfer has `id`, `phase` (`prepare` or `finalize`), `from`, `to`, and `expected`. This list also performs the usual lost-turn sweep. An ordinary fork must use a new owner identity and does not acquire its parent's sessions.

For a coordinated handoff, persist the decision outside xr and use a unique transfer ID per session. Each command uses the same arguments:

```sh
xr transfer prepare "$id" --transfer "$tid" --owner "$old" --generation "$gen" --to "$new"
xr transfer abort "$id" --transfer "$tid" --owner "$old" --generation "$gen" --to "$new"    # only before decision
xr transfer finalize "$id" --transfer "$tid" --owner "$old" --generation "$gen" --to "$new"
xr transfer release "$id" --transfer "$tid" --owner "$old" --generation "$gen" --to "$new"
```

Prepare installs a durable fence under the same cross-process lock as turn decisions. Both owners are rejected while prepared and after finalize. Finalize advances the generation; release removes the fence only after the coordinator has finalized all sessions and authorized activation. Abort durably records the pre-decision abort and removes its fence. Retrying a completed phase is safe; a transfer ID cannot be reused. A cancelling turn must settle before preparation. Worker/supervisor lifecycle events and lost-turn observation continue while fenced; the fence applies to orchestrator mutations, not the running turn itself.

Explicitly adopt a legacy unowned session with `xr transfer adopt "$id" --transfer "$tid" --owner unowned --generation 1 --to "$owner" --lineage "$workflow"`; adoption is recorded and only succeeds for an unowned session. Ownership fencing coordinates cooperating local processes; it is not authentication against a malicious local user. The caller must durably coordinate the decision and release across multiple sessions: xr does not provide an atomic multi-session transaction.

## Turn lifecycle

Every turn, foreground or detached, runs as a transient systemd user service named `xr-<id>-t<n>.service`. The launcher records a `launch` event and runs `systemd-run --user` inside one state transaction; the unit's main process is `xr run-turn <id> <n>`, the supervisor. It reads the turn's spec (`runs/<id>/turn-<n>-spec.json`, checked against the sha-256 in the `launch` event), records `start`, runs the harness with stdout to `turn-<n>.jsonl` and stderr to `turn-<n>.err`, kills it at `--max-time` plus a grace period, records `harness-exit`, then parses the turn log, validates the envelope, verifies a chore, and records the verdict and the terminal `end` in one decision. The unit's own output goes to the journal: `journalctl --user -u xr-<id>-t<n>.service`. A foreground command waits for its unit in-process; killing it does not stop the turn, `xr cancel` does.

A turn's state derives from its events and, while it has no terminal event, its unit:

| state | meaning |
|---|---|
| launched | the `launch` is recorded; the supervisor has not started the harness yet |
| running | the harness runs, or the supervisor is post-processing its answer |
| stalled | running, and the turn log and `.err` have not grown for the stall window (10 minutes; `XR_STALL_S`), counted on the monotonic clock: time the host spends suspended is not idle time |
| ended | `end` is recorded, with status done, question, blocked, failed, malformed, timeout, launch-failed or harness-failed |
| lost | the unit stopped with no `end`: the supervisor died, or the launcher died between `launch` and `systemd-run` |
| cancelling | `xr cancel` recorded `cancel`; the unit is stopping |
| cancelled | cancelled, then lost |

Stall detection applies to the harnesses that stream their turn log (claude, codex, omp). zcode writes one final object and agy reports no progress, so their turns are bounded only by `--max-time`, and `xr wait --json` reports `progress: "unobserved"` for them. Liveness comes from systemd, never from heartbeats. Any observer (a launcher, `xr wait`, `xr cancel`, `xr recover`) that finds an open turn whose unit is gone records `lost`.

The supervisor decides a turn's end status once, in this order: timeout; a non-zero harness exit (harness-failed when the turn log holds no session id and no event the harness parser can read, else failed; the harness code stays in `end.exit`); a missing or malformed envelope; the envelope's status failed, blocked or question; for a done chore, a verification failure (failed); else done.

`xr wait` settles a target when its turn is terminal, and with `--for attention` (the default) also when it stalls; with `--for end` it reports a stall on stderr once and goes on waiting. A target is `<id>:<turn>` or `<id>`, the session's latest turn when the wait starts. `--any` (the default) returns when one target has settled, with the exit code of the first settled target in argument order; `--all` returns when every target has, with the first non-zero code in argument order. `--timeout` exits 14 and lists every target's state; it changes no turn. Run it as a background command: it wakes on every change to the event log (inotify) and checks units every 5 seconds.

`xr cancel <id>` records `cancel`, stops the unit with `systemctl --user stop` and exits 12 once the turn is cancelled. When the supervisor's `end` came first, the turn keeps that end. When the stop fails, the turn stays cancelling and keeps its slot, and a repeated `xr cancel` retries the stop.

`xr recover` records `lost` for every turn whose unit is gone, deletes the `*.tmp` leftovers of interrupted launches, and lists lost, cancelled and dead legacy turns with the command that continues each. `xr recover --finish <id>` runs the supervisor's post-processing for a lost turn whose supervisor died after its harness exited (it needs the `harness-exit` event and refuses a cancelled turn). `xr recover --resume <id>` launches the next turn of a lost or cancelled session: a turn that had started resumes the harness session with the notification `<xr-message kind="notification" session="<id>" turn="<n>">Resume working from where you stopped.</xr-message>`; one that never started is relaunched with its own message, in the harness session of an earlier turn that started or else in a new conversation. Without a harness session id to resume (zcode reports its id only in its final object), it refuses and prints the command that relaunches the brief as a new session.

## Exit codes

One table for `xr wait` and for the foreground launching commands:

| code | meaning |
|---|---|
| 0 | done; plan or review verdict AGREE |
| 1 | failed: worker status failed, harness non-zero exit, harness-failed, launch-failed, chore verification failed |
| 2 | usage error, or a refusal before any turn starts |
| 3 | plan or review verdict REVISE |
| 4 | plan or review verdict BLOCKED |
| 5 | malformed envelope or verdict |
| 10 | the worker asked questions (`xr reply`) |
| 11 | the worker is blocked (envelope status blocked) |
| 12 | lost or cancelled |
| 13 | stalled |
| 14 | the wait's own `--timeout` elapsed |
| 70 | internal error |
| 124 | the turn hit `--max-time` |

`xr record` and `xr recover --finish` use the same codes for the turn they record or finish; for `xr record`, 3 and 4 report the recorded verdict, not a failed recording.

## The envelope

Every turn ends with one JSON object, as structured output (codex `--output-schema`, claude `--json-schema`, from `envelope-verdict.schema.json` or `envelope-report.schema.json`) or as the last fenced json block of the answer (omp, zcode, agy, told so by the nudge):

```json
{"status": "done", "summary": "what was done, found and left", "verdict": null, "questions": null, "blocked": null, "report": {"files_modified": ["src/A.java"], "report_path": null}}
```

`status` is done, question, blocked or failed. A done plan or review turn carries a `verdict` (the plan-verdict object below), a done impl or chore turn a `report`; a question turn carries `questions` (`[{"id": "Q1", "question": "...", "options": [...], "blocks": "..."}]`), a blocked turn `blocked` (`{"reason": "auth|approval|missing-input|environment|other", "detail": "..."}`), and a failed impl or chore turn may carry the `report` of what it touched. Every other key is null or absent. A bare plan-verdict object with no `status` on a plan or review turn reads as done with that verdict. xr saves the envelope as `runs/<id>/turn-<n>-envelope.json`.

When a turn ends with questions, `xr reply <id> Q1="..." Q2=@file` must answer each open question exactly once; a missing, unknown, duplicate or empty answer, a stale `--turn N`, or a session with no open question is refused before anything is written. The reply records the answers and launches the next turn in one decision, with the message `<xr-message kind="answer" session="<id>" turn="<n>"><answer id="Q1">...</answer></xr-message>`. `xr ask` on a session whose latest turn asked is refused. An `xr ask` message reaches the worker XML-escaped as `<xr-message kind="follow-up" session="<id>" turn="<n>">...</xr-message>`, where `n` is the turn it follows. Question ids are letters, digits, `.`, `_` and `-`, starting with a letter or digit, so each fits a `Q1=` argument.

## Profiles

`${XDG_CONFIG_HOME:-~/.config}/xr/profiles.json` names bundles of a model, a thinking level and the kinds each is for, with notes on when to use it:

```json
{"profiles": [{"name": "review", "model": "codex:gpt-6.1-sol", "thinking": "medium", "kinds": ["review"], "notes": "default code reviewer"},
              {"name": "chore", "model": "agy:gemini-3.8-flash-medium", "thinking": null, "kinds": ["chore"], "notes": "agy chores"}]}
```

`model` is `<harness>:<model>`; a chore profile has no thinking level and no other kind. `--profile <name>` on a launching verb stands for the profile's `--model` and `--thinking`, which xr validates against the live model list as it does typed flags. A typed `--model` or `--thinking` next to `--profile` is a usage error, and so is a kind the profile does not list. On `xr ask` the profile must run the session's own model, since an ask keeps the model; it sets the thinking level. `--idem` hashes the flags as typed, so a replay does not depend on the profile file. `xr profiles` lists each profile with the findings, evidence check, independent labels and precision `xr calib` has for its harness, model and kinds, summed over effort levels. The peer-guard mod asks for model and effort before a launch with a raw `--model` or `--thinking`, and not before one that names a profile.

## Claude Code integration

Every launch records the Claude Code session that ran it, from `CLAUDE_CODE_SESSION_ID`, as `orchestrator` in its `launch` event. `xr list --json` prints one object per session with its latest turn's state, `attention` (question, blocked, failed for failed, harness-failed, launch-failed, malformed or timeout, stalled, lost; null when it needs nothing), `next`, the command to run, and `verdict` (AGREE, REVISE, BLOCKED, MALFORMED, or null); it records lost turns first. `--orchestrator <id>` keeps the sessions one Claude Code session launched, `--attention` those that need attention. Its stall check is one-shot: a running turn of a streaming harness whose log and `.err` have not changed for the stall window since its start. The xr-bridge mod (dotfiles `home_dir/.claude/mods/xr-bridge`) runs it after each turn and shows a band above the prompt when a session of this Claude Code session needs attention.

A Claude Code subagent is a participant like any harness. `xr template subagent --kind review` prints a brief whose output contract is the envelope of that kind and which ends with the marker `<xr-envelope-contract kind="review"/>` (`kind="plan" plan="<file>"` for a plan review). For an Agent call whose prompt holds the marker, xr-bridge checks the subagent's final report with `xr envelope-check -` and records it with `xr record --harness cc-subagent`, which appends a session of one ended turn (a `launch` with unit `cc-subagent`, the verdict of a review or plan, the `end` with the envelope's status) read with the envelope rules of its kind. So `xr list`, `result`, `status`, `tail`, `calib` and `label` cover subagents; xr refuses to run a turn of such a session, and its questions go back to the subagent through SendMessage. A later report of the same subagent (`--agent`, after a SendMessage continuation) is the next turn of the same session, so its attention follows the latest report. The mod checks and records each report after the Agent result returns, in the subagent's own directory (its worktree when isolated), and on a malformed report tells the orchestrator what was wrong with a later tool result; a missing, older or slow xr is skipped without a word.

`xr template handoff` prints a zero-context brief (task, context, relevant files, current state, what was tried, decisions, acceptance criteria, constraints; investigate-only means do not edit), and `xr template advisor` the analysis-only suffix for an opinion from another model family.


`xr tail [<id>] [--limit 20]` prints the last tool calls and assistant messages of the latest turn, one line each (`tool  <call>`, `say   <text>`), read by the harness's own parser: claude's stream-json, codex's items, the omp and agy event log; zcode and recorded subagents give their final text.

## Concurrency

A session runs one turn at a time: a launch is refused (exit 2) while the session's latest turn is not terminal. Each harness has slots, one by default; `${XDG_CONFIG_HOME:-~/.config}/xr/slots.properties` raises them (`codex=2`), and agy always has one (its terms ask for human-paced use). A slot is held from a turn's `launch` to its terminal event, across detached launches and xr processes; a turn whose supervisor died frees its slot once an observer records `lost`. A launch over capacity is refused and names the turns that hold the slots. Turns started before units count while their process is alive.

`--idem <key>` makes a launch idempotent: the key is stored in the `launch` event of the transaction that checks it, together with a sha-256 of the request (verb, flags, brief or message content). A retried call with the same key and request prints the first launch's receipt with its current state and exits 0 without launching, before the verb validates the model, asks for IntelliJ or checks anything else; the same key with another request exits 2.

The retry breaker refuses `ask`, `reply` and `recover --resume` on a session whose last three turns never really ran (launch-failed, harness-failed, or lost without a cancel), naming them with their `.err` and journal locations. `--reset-breaker` clears it.

Herdr can manage multiple interactive agents in terminal panes, but it does not replace xr's plan-verdict/disposition protocol, chore acceptance checks or harness-specific IDE configuration.

## Friction and health

xr records what goes wrong as friction, so it can be fixed from data. Each occurrence has a kind, the harness and model, the session and turn when known, the orchestrator (CLAUDE_CODE_SESSION_ID, else XR_OWNER), a one-line detail and a fingerprint: the kind and a sha-256 of the detail with ids, UUIDs, paths, digests, numbers and quoted values replaced, cut to 8 hex digits (`usage-error-3fa9c1d2`), so occurrences of one problem group together.

| kind | recorded by | when |
|---|---|---|
| malformed-envelope | the supervisor, `xr recover --finish`, `xr record` | a turn or a subagent report ended without a valid envelope (the detail says what was wrong) |
| stalled | `xr wait`, `xr list --json` | a running turn's log stopped growing for the stall window; once per turn |
| timeout | the supervisor, `xr recover --finish` | xr killed the turn at `--max-time` |
| lost | any observer that records `lost` | a turn's unit stopped with no `end` |
| breaker-trip | every command | a launch refused by the retry breaker |
| reply-refused | `xr reply` | a refused reply (missing, unknown or stale answers, no open question, a busy session) |
| usage-error, internal-error | every command | any other exit 2, any exit 70 |
| unanswered-question | `xr health`, when it reads the log | a turn's questions without `xr reply` for an hour (`XR_UNANSWERED_S`); never written |
| guard-denial, cli-usage, retried-launch | `xr friction add` (the xr-bridge mod) | peer-guard denied an xr command; an xr Bash command exited 2 with no friction of xr's own; the same launch ran again within minutes |

Recording is best effort: it runs under the state lock, and a failure to record is swallowed, so friction never changes what a command does or exits with. A `cli-usage` added within 2 minutes of a usage error, breaker trip or refused reply that xr recorded for the same orchestrator is that failure and is not recorded again (`xr friction add` prints `covered <fingerprint>`); one with no such twin is a failure xr never saw, such as the wrapper's build failing.

`xr health` reads the friction of the last `--days` (7) against the same span before it: counts by kind and harness with their trend (new, up, down, flat), the top fingerprints with their counts, harnesses, latest example and the sessions they came from, then the reviewer table of `xr calib`. `xr friction resolve <fingerprint> --commit <sha>` records a fix; health then hides the fingerprint until it occurs again after the resolution, and shows it as regressed. `--json` prints the same as one object; its `alert` lists the fingerprints that need work: unresolved with at least 3 occurrences in the window, or regressed. The xr-bridge mod shows a one-line band at session start when `alert` is not empty, pointing at the `/xr-improve` skill, which takes the top item through a fix, a build, a review by another model and the user's go-ahead to merge.

## Install

```sh
ln -sf ~/depot/personal/local-ai-tools/tools/xr/xr ~/.local/bin/xr
```

The project is a Maven build (`pom.xml`, Java 27, no runtime dependencies), so `./mvnw package` in `tools/xr` produces `target/xr.jar`. The wrapper sets `XR_HOME` to this directory and builds on demand: when no cached jar matches the current sources, resources and `pom.xml`, it runs `./mvnw package` and copies the jar into `${XDG_CACHE_HOME:-~/.cache}/xr`, then runs `xr.Xr` from there. xr reads the templates from the classpath. It uses `XR_HOME` only to find the IdeaFacade4J launcher, so IDE runs fail with an error that names `XR_HOME` when it is unset. Turns need a running systemd user manager (`systemctl --user is-system-running`); a turn's unit runs `xr run-turn` with the same java and jar as the launching xr, with the launcher's environment.

`./mvnw verify` runs the tests, including end-to-end tests that start real units named `xrtest-*` through `systemd-run --user` with a scripted fake harness.

## State

State lives in `${XDG_STATE_HOME:-~/.local/state}/xr`. It holds `reviews.jsonl`, the append-only event log, `friction.jsonl`, the friction log (above), `invocations.jsonl`, the CLI invocation log (flag names and positional counts, resolved targets, exit and duration, and caller identity; no argument values), `state.lock`, the one lock every decision and every friction append takes, and `runs/<id>/` with each run's brief, prompts (`turn-<n>-message.md`), turn specs (`turn-<n>-spec.json`), envelopes, turn logs and omp sessions.

Invocations other than `run-turn` record one line on completion or `exit: "terminated"` on SIGTERM/SIGINT; SIGKILL cannot run the shutdown hook and leaves no invocation line.

## Plan review

`xr plan` reviews a plan file with a read-only reviewer. It takes the flags of `xr start` plus `--plan <abs path>`, which the reviewer reads itself. Each turn that ends done carries a verdict: AGREE, REVISE or BLOCKED. REVISE and BLOCKED carry findings, and AGREE carries none. A malformed answer, such as a missing JSON block or AGREE with findings, exits 5 and is never read as AGREE. A turn may also ask questions (exit 10), which `xr reply` answers without dispositions. agy runs implementation sessions and chores, so `start` and `plan` refuse an `agy:` model.

Every `xr plan` launch and every `xr ask` of a plan session checks the current plan before a model turn; invalid plans exit 2, with no skip flag. `xr record` and `xr template` do not enforce this check. Run `xr plan-check <file> --write` to validate and refresh its generated schedule.

Plans need `## Goal` (non-empty text), `## Checks` (`- C1: acceptance check`, at least one), `## Budget` (one positive cost), `## Tasks` (a markdown table with `Task`, `Cost`, `After`, `Unblocks`, `Work` columns), and `## Not doing` (at least one list item). Headings are case-insensitive; other sections are ignored. Tasks use IDs like `T1`, `After` is `-` or comma-separated task IDs, `Unblocks` is a non-empty comma-separated list of check IDs, and `Work` is non-empty. Every check must have a task; IDs must be unique and dependencies acyclic. Costs are positive decimals with `m`, `h` or `d` units (`1d = 8h`) that resolve to whole minutes; total task cost cannot exceed budget. See [the plan-check plan](docs/plans/plan-check.md).

Scheduling uses the critical path method with unlimited workers. Slack is the delay allowed without increasing makespan; a critical path is one longest task chain. Wave 0 contains tasks without predecessors, and each later wave is one beyond its deepest predecessor; tasks in a wave can run in parallel. Generated `## Schedule` content is never validation input. The checker judges structure, not whether work actually serves the goal.

A plan review runs until the reviewer agrees or blocks; there is no round limit. After a REVISE, xr prints the open finding ids and the next `xr ask` command. Answer with `xr ask <id> @file`, where the file has a `## Dispositions` section with one line per open finding:

```
F1: accepted - split the migration into two steps

F2: rejected - the rollback is already covered in section 4
```

Each resolution is `accepted`, `rejected` or `superseded`, and every line needs a reason. The open findings are those of the last valid verdict that no later dispositions cover, so after a question-and-answer exchange the next `xr ask` needs dispositions only for findings not yet disposed. xr refuses a message with a missing, unknown or duplicate id, or with an empty reason, before any turn starts. An accepted finding with an unchanged plan file prints a warning and is not refused.


## Review findings and calibration

A code review (`xr start`) ends with the same verdict as a plan review, and xr records it as a verdict event. A review that ends done exits 0 for AGREE, 3 for REVISE and 4 for BLOCKED; a missing or malformed verdict exits 5 and is recorded as `verdict: MALFORMED`. An `xr ask` on a review with open findings must carry a `## Dispositions` section covering each of them, as for plans.

Evidence cites `path:line` and quotes the code there. When xr records a verdict, it checks every finding's evidence against the files and stores `evidenceCheck` on the finding: `verified` (the lines exist and each quote is near them), `quote-mismatch`, `bad-ref` (missing file or line past the end) or `no-ref`. Plan findings get the same check.

`xr label <id> --source <harness:model> F1=accept:verified F2=reject:unverified` records an agent's judgement of a review's or plan's findings; all xr traffic is agent-to-agent, so labels come from agents. `--source` names the labelling agent, and each item carries its basis: `verified` (the labeller re-checked the cited code itself), `outcome` or `unverified`. xr refuses a label whose source is the reviewer's own model, through any harness (`omp:openai-codex/gpt-6.1-sol` and `codex:gpt-6.1-sol` are the same model).

`xr calib` prints one row per reviewer (kind, harness, model, effort): findings, the evidence-check share, the orchestrator's dispositions, the independent labels and their precision once a reviewer has 30 of them, then the labels per source. An independent label has basis `verified` or `outcome` and comes from another model; `unverified` and self-graded labels are listed per source and never counted. The orchestrator's dispositions are not a precision measure either: it accepted 314 of 326 plan findings in its first month.

The `orch a/r/s` column preserves its three-counter format: `fix` counts as accepted, `reject` counts as rejected, and `defer` is excluded from those counters while remaining in the finding count and disposition log.

`xr calib --outcome <git repo>` adds the outcome check for the reviews whose project is in that repository. For each finding the orchestrator accepted (including `fix`), it diffs the last commit at or before the verdict against HEAD and counts the finding as an independent accept when the diff changes lines within 3 of a cited `path:line` range. No change says nothing, so the check never rejects; uncommitted changes do not count, and it runs read-only git commands only.

## Event log

`reviews.jsonl` holds one JSON object per line: `launch` (with `orchestrator` since 2026-11-10), `start`, `harness-exit` and `end` per turn, `lost` and `cancel` when they happen, `verdict` per review or plan round, `dispositions` with the `xr ask` that answers a round, `answer` with the `xr reply` that answers a turn's questions, `breaker-reset`, and `label`. A decision of several events (an answer and its launch, a verdict and its end) is one `{"ev":"batch","events":[...]}` line, so it is in the log completely or not at all. Every shape xr has written still reads: a `start` without a `launch` is a turn from before units, whose liveness is its pid, and an `end` without `status` is done for exit 0 and failed otherwise. A line that does not parse, or does not fit its session (a later turn with no turn-1 start, an agent turn in a chore, a transition the turn state machine does not allow), is skipped, and every command that reads the log prints one warning with the count and the first line numbers. An unterminated last line is a write in progress and is ignored without a warning.

## IDE navigation

`--ide auto|require|strict|off` controls the IntelliJ facade (`idea-facade4j`) for `start`, `impl`, `plan` and `ask`. The project needs a `.mcp.json` that registers the facade. With `auto` (the default), xr wires the facade when that file exists and IntelliJ answers. With `require`, xr refuses to start without it. With `strict`, xr also takes the shell search tools away: omp gets `--tools=read` (or `read,edit,write` for impl), and claude loses Grep and Glob and keeps only the allowed Bash rules. Use `strict` for a model that keeps using grep and sed when the facade is there. Codex always keeps its shell, so `--ide strict` on codex is a usage error.

Codex gets the facade through `-c mcp_servers.idea-facade4j.*` overrides built from the project's `.mcp.json`, with the read-only facade tools for a review and the edit tools added for impl. Chores never get the facade.

## Impl access

`xr impl --access edit|full` fixes what an implementation session may do; the session keeps it for every later `ask`, `reply` and `recover --resume` turn. `edit` (the default) is a session that edits files, runs the brief's build and never commits (`nudge-impl.md`). `full` is for long sessions in their own worktree that run builds, Docker and local servers and commit one commit per step: its instructions (`nudge-impl-full.md`) allow any build, test, Docker or local-server command the brief needs, and commits on the current branch and merges of another branch into it when the brief asks for them, and forbid pushing, creating or switching branches, rebasing, resetting published history, stashing and opening PRs or issues. Per harness, `full` means:

- codex runs with `-s danger-full-access` on the first turn and `-c sandbox_mode="danger-full-access"` on resumed turns, instead of `workspace-write`.
- claude allows every Bash command (`--allowedTools Bash`) and no longer denies `git commit`; `git commit` and `git merge` are allowed, and push, checkout, reset, stash, apply, restore, `git commit --amend`, rebase, switch, branch, pull, remote and tag are denied by exact command prefix. The brief needs no `## Build` section.
- omp and zcode already give an impl session their full tool set, bash included, so only the instructions change.

For every harness, full access relies on the instructions to keep the session off the remote, on its branch and off published history. Claude's deny list is a best-effort backstop that holds exact prefixes only, so forms with global options (`git -C . push`), reordered flags (`git commit -m x --amend`), aliases or scripts escape it; a glob before the subcommand would also match commit messages. The nudge is the guard for every harness.

`--access full` with `--ide strict` is a usage error: strict takes the shell away from omp and leaves the facade as claude's only search, and full access is a shell that runs any command. `start`, `plan`, `chore` and `ask` take no `--access` flag. Event logs written before `--access` existed read as `edit`.

## Dry run

`XR_DRY_RUN=1` makes the launching verbs print the `systemd-run` command they would run (without its `-E` variables), then the harness command, one `argv:` line per element, and a `cwd:` line, then exit 0. It starts no unit and appends no event.
