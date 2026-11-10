# xr as the orchestration layer for Claude Code

Goal: Claude Code (Opus) orchestrates omp, codex, claude, zcode and agy turns and its own native subagents through xr, with reliable two-way, schema-driven communication, and xr improves itself from its own friction data.

Sources: the source of Paseo (getpaseo/paseo 4c9c59e), Orca (stablyai/orca 225bea69) and Herdr (herdrdev/herdr ee5bfb5), read on 2026-11-10; usage of xr (703 calls in 30 days), the chunky-boi lane scripts (160) and orch (0); systemd 255 man pages systemd-run(1) and systemd.unit(5) on the target machine; an strace of `FileChannel.lock` on OpenJDK 27 build 27+35, which issues `fcntl(F_SETLKW)`, a POSIX record lock, and not `flock(2)`.

Platform: Linux with a running systemd user manager (`systemctl --user is-system-running`), Java 27, no runtime dependencies. xr uses OS facilities instead of rebuilding them: transient systemd user units for turns and their liveness, one file lock for state, inotify through `WatchService` for waiting.

## Decisions

- D1. xr stays a CLI with no daemon of its own. Paseo and Orca need a daemon because their workers are long-lived interactive TUIs; xr turns are one-shot (`claude -p`, `codex exec`, `omp -p`, zcode, agy). The systemd user manager supervises turns; it is part of the OS, not an xr process. The wake-up mechanism is Claude Code's own: a blocking `xr wait` run as a background Bash command re-invokes the orchestrator when it exits.
- D2. No screen scraping. Herdr and Orca infer state from terminal text; xr derives a turn's state from its event log, the harness's structured stream and the state of the turn's systemd unit, as the turn state machine in 1.3 defines. Process liveness comes from systemd, never from pid probing or heartbeats; worker progress comes from the growth of the harness's own turn log.
- D3. A worker asks by ending its turn (Orca's one-shot form, not a blocking call). Its final structured answer is an envelope with `status: "question"`; xr records the questions and the orchestrator answers with `xr reply`, which resumes the same session with the answers. This works under every sandbox (codex read-only cannot write xr's state dir, so a worker-side `xr report` command would not).
- D4. One envelope schema for every turn of every harness, including Claude Code subagents. The plan/code verdict becomes one payload of it.
- D5. Claude Code is the task graph for now (Paseo's position). xr adds what the orchestrator cannot see: slots, a retry breaker and a stall detector. A `tasks.jsonl` DAG (Orca) waits until the lanes migrate (phase 3).
- D6. orch is retired after phase 1 lands: unused for 30 days, and its DAG/scheduler ideas are covered by D5. The lane scripts migrate onto xr in phase 3.

## The envelope

Every turn ends with one JSON object, validated in one place (`xr.envelope.Envelope`) and checked against the schema files by a test:

```json
{
  "status": "done | question | blocked | failed",
  "summary": "three sentences: what you did, what you found, what is left",
  "verdict": { "verdict": "AGREE|REVISE|BLOCKED", "summary": "...", "findings": [ ... ] },
  "questions": [ { "id": "Q1", "question": "...", "options": ["a", "b"], "blocks": "what cannot continue without the answer" } ],
  "blocked": { "reason": "auth | approval | missing-input | environment | other", "detail": "..." },
  "report": { "files_modified": ["..."], "report_path": "..." }
}
```

`verdict` is the existing plan-verdict object unchanged (`verdict`, `summary`, `findings`, as `plan-verdict.schema.json` requires), so `PlanVerdict.fromJson`, the evidence check and calibration read it as they do today. `report` has no outcome field: `status` alone says whether the work succeeded, so a done envelope with a failed report cannot be written.

Every top-level key is present in the schema and nullable, because codex's `--output-schema` and claude's `--json-schema` take one schema per call; the validator treats an absent key and `null` the same. The matrix below is enforced in Java, not in the schema. Kinds are the existing `Kind` values: plan and review carry verdicts, impl and chore carry reports.

| status | summary | verdict (plan, review) | report (impl, chore) | questions | blocked |
|---|---|---|---|---|---|
| done | required | required | required | forbidden | forbidden |
| question | required | forbidden | forbidden | required, non-empty, unique ids | forbidden |
| blocked | required | forbidden | forbidden | forbidden | required |
| failed | required | forbidden | optional (files touched so far) | forbidden | forbidden |

A verdict on an impl or chore turn and a report on a plan or review turn are always forbidden. Verdict BLOCKED (the plan needs a user decision) and status blocked (the worker cannot proceed: auth, approval, environment) are different things; a reviewer with a plan-level blocker returns status done with verdict BLOCKED. A worker that has done part of the work and needs an answer returns status question and puts the partial state in `summary`. Question ids are the worker's; a worker that asks the same thing again in a later turn reuses the id, and xr binds every answer to the turn that asked it.

Legacy shape: a final answer that is a bare plan-verdict object (no `status` key) on a plan or review turn reads as status done with that verdict, so saved answers, `xr verdict-check` and its fixtures keep working. Any other answer that fails the matrix is malformed.

Orchestrator-to-worker text is wrapped in an envelope the worker can tell from content (Paseo): `<xr-message kind="answer|follow-up|notification" session="<xr id>" turn="<n>">…</xr-message>`, XML-escaped. An answer message holds one `<answer id="Q1">…</answer>` element per question.

## Phase 1: two-way channel, detached turns and waiting

### 1.1 Envelope and producer migration

1. `xr.envelope.Envelope` parses and validates the matrix; `xr envelope-check <file> --kind plan|review|impl|chore` reads a saved final answer with the same rules and exits 0 valid, 5 malformed.
2. Schemas: `envelope-verdict.schema.json` (plan, review) and `envelope-report.schema.json` (impl) replace `plan-verdict.schema.json` as the structured-output schema in `Claude.java` (`--json-schema`, today only for plan and review, line 69) and `Codex.java` (`--output-schema`, lines 57 to 61), on first and resumed turns alike; the verdict sub-schema is generated from `plan-verdict.schema.json` so `PlanVerdictSchemaTest` keeps the two in step. omp, zcode and agy get the envelope as a final fenced json block through `nudge.md`, `nudge-plan.md`, `nudge-impl.md` and `nudge-chore.md`.
3. Consumers: `PlanRounds.verdictEvent` parses the envelope and hands `envelope.verdict` to `PlanVerdict.fromJson`; a plan or review turn with status question, blocked or failed records no verdict event. The full envelope is saved as `runs/<id>/turn-<n>-envelope.json`.
4. Order of the switch: first the parser with the legacy shape together with the envelope-aware consumers (item 3), tested with both output shapes (bare verdict and envelope) through `PlanRounds.verdictEvent`, so every later step is read correctly; then the per-harness schema and nudge change, one harness at a time, each with a recorded first-turn and resumed-turn fixture in `src/test/resources/fixtures/envelope/<harness>/` (the `TurnLogFixtureTest` pattern). No harness switches without both fixtures, and no producer switches before the consumers.

### 1.2 Event log: one lock, complete records

1. One locking primitive: `FileChannel.lock()` on `$STATE/state.lock`. On Linux this is a POSIX record lock (`fcntl F_SETLKW`, verified by strace), released by the kernel when the process dies. It is per process, so xr keeps one lock holder per JVM (a `ReentrantLock` around the channel lock) and never opens a second descriptor on `state.lock`. It replaces the per-harness `STATE/<harness>.lock` launch lock (`Runner.launchLock`) and the `synchronized (APPEND)` block in `StateLog`.
2. Every decision that reads state and appends events runs as `StateLog.transaction(history -> events)`: take the lock, read the log, decide, render the decision as one line, write it with one append, `force(false)`, release. A decision with one event is that event's line as today. A decision with several events (answer and launch, verdict and end, breaker-reset and launch) is one `{"ev":"batch","events":[...]}` line, and the reader unpacks it into its events in order. A line is the unit of atomicity, so a decision is either fully in the log or not at all: no valid prefix of a decision can exist. Reads that decide nothing (`status`, `result`, the scan in `wait`) take no lock.
3. Torn writes: before writing, the transaction reads the last byte of `reviews.jsonl`; when it is not `\n`, it writes `\n` first, so a record cut short by a crash stays one skipped line and the new record starts on its own line. Readers ignore an unterminated final line without a warning (it may be a write in progress); a terminated line that does not parse is skipped with the existing warning.
4. No sequence numbers. Under the lock the file order is the total order of events. A late or duplicate write cannot regress a turn because the turn state machine (1.3) accepts each transition only from its allowed states; an event that does not fit is skipped like any other line that does not fit its session today (README, Event log), with the existing warning.

### 1.3 Turns as systemd user units

1. Every turn, foreground or detached, runs as a transient user service named `xr-<id>-t<n>.service` (prefix overridable by `XR_UNIT_PREFIX` for tests). The launcher, inside one state transaction: checks the preconditions (1.5, 1.6, 1.8, 1.9), writes the turn specification (item 6), appends a `launch` event `{id, turn, ts, unit, spec, specSha256, idem?, harnessSession?, opening?}`, then runs `systemd-run --user --unit=<unit> --property=Type=exec --property=RuntimeMaxSec=<max-time + kill grace + post-processing budget + 60 s> --property=KillMode=control-group --working-directory=<project> -E NAME... -- <java> -cp <the jar xr runs from> xr.Xr run-turn <id> <n>`, and releases the lock only after `systemd-run` returns. `Type=exec` makes `systemd-run` fail when the command cannot be executed (systemd-run(1)). `-E NAME` without a value copies a variable of the launcher's environment (systemd-run(1)); xr passes every variable it has, because a user unit does not inherit the caller's environment. A non-zero `systemd-run` appends `end` with status launch-failed in the same transaction.
2. No `--collect`: with the default `CollectMode=inactive` a unit that exits 0 is unloaded, and a failed unit stays loaded with its `Result` and `ExecMainStatus` until `systemctl --user reset-failed` (systemd.unit(5), CollectMode=). xr reads them for diagnostics and resets the unit after it has recorded the turn's terminal state.
3. The unit name is the durable launch identity: it is recorded before the unit exists, systemd refuses a second unit of the same name, and every later observer can ask systemd about it. `xr run-turn` is the unit's main process (the supervisor); it appends `start` (the harness child's pid, `InvocationID`, the turn log path), runs the harness with stdout to `turn-<n>.jsonl` and stderr to `turn-<n>.err` as today, kills it at max-time plus grace as today, appends a `harness-exit` event (exit code, whether xr killed it at the time limit) as soon as the harness process has ended and before any post-processing, then parses the turn log, validates the envelope, runs `Chore.verify` for chores, and only then appends the terminal `end` event (status, exit code, harness session id, envelope path) together with any verdict event in one transaction, and exits. This replaces today's order, where `Runner.runTurn` appends `end` (Runner.java:127) before the verdict and the chore check (Runner.java:133 to 143). The unit's own stdout and stderr go to journald (`journalctl --user -u <unit>`). Worker execution and post-processing have separate budgets: the supervisor kills the harness at max-time plus kill grace, then runs post-processing under its own budget, which is 2 minutes for parsing and validation plus, for chores, `Chore.ACCEPTANCE_TIMEOUT` (10 minutes, Chore.java:164). `RuntimeMaxSec` is the sum plus 60 s and is only the backstop for a hung supervisor, so a worker that ends at its limit still gets its full verification. Tests scale the budgets with `XR_KILL_GRACE_S` (existing) and a new `XR_ACCEPTANCE_TIMEOUT_S`.
4. Foreground `xr start|impl|plan|chore|ask|reply` launch the unit, then wait for it in-process (1.4) and exit with the turn's exit code. Killing a foreground xr no longer kills the turn; `xr cancel <id>` stops it (item 5). `--detach` returns at once with a receipt. Every mutating verb with `--json` prints the receipt `{id, turn, unit, state, next}`, where `next` is the exact command to run next (Orca), normally `xr wait <id>:<turn>`.
5. Turn state machine. A turn's state derives from its events and, only while it has no terminal event, its unit:

| state | condition | terminal |
|---|---|---|
| launched | `launch`, no `start`, unit `activating` or `active` | no |
| running | `start`, no `end`, unit `ActiveState` `active`, `activating`, `deactivating` or `reloading` | no |
| stalled | running, and the turn log and `.err` unchanged for the stall window (1.4) | no |
| ended | `end` present; its status is done, question, blocked, failed, malformed, timeout, launch-failed or harness-failed | yes |
| lost | `lost` present, or no `end` and the unit `inactive`, `failed` or `not-found` | yes |
| cancelling | `cancel`, no terminal event | no |
| cancelled | `cancel`, then `lost` | yes |

The supervisor appends `end` before it exits, while its unit is still active, so a unit that is no longer active and a log with no `end` means the supervisor died (killed, OOM, `RuntimeMaxSec`) or the launcher died between `launch` and `systemd-run`. The first observer that sees this (any launcher, `xr wait`, `xr recover`) appends `lost` inside a transaction after re-reading the log and re-querying the unit, with the unit's `Result` and `ExecMainStatus` when systemd still has them. Allowed transitions: `launch` then `start`, `cancel`, `end` or `lost`; `start` then `harness-exit`, `cancel`, `end` or `lost`; `harness-exit` then `cancel`, `end` or `lost`; `cancel` (at most one per turn, only before a terminal event) then `harness-exit` (when the turn has a `start` and no `harness-exit` yet), `end` or `lost`. `cancel` and `harness-exit` are independent facts of a turn, so both orders are kept; a cancel during post-processing stops the unit like any other, and a cancelled turn is never finished by `recover --finish`; `lost` then `end` only through `xr recover --finish` (1.7). Anything else is skipped.

Cancellation: `xr cancel <id>` appends `cancel` in a transaction (refused with exit 2 when the latest turn is already terminal), then runs `systemctl --user stop <unit>`, which returns once the stop job has finished, then reconciles: no `end` and the unit inactive gives `lost`, which with the earlier `cancel` is the cancelled state, exit 12. When the supervisor appended `end` before the stop reached it, `end` wins and the turn is ended with that status; the cancel is moot. When `systemctl stop` fails, `cancel` stays recorded, the turn stays cancelling and keeps its slot, `xr cancel` exits 1 with the systemctl error, and a repeated `xr cancel` retries the stop without a second `cancel` event. A cancelling turn holds its slot and its session until it is terminal.

6. Turn specification. Inside the launch transaction and before the `launch` event, the launcher writes `runs/<id>/turn-<n>-spec.json` and `turn-<n>-message.md` (the prompt, already written per turn today), each to a temporary file in the run directory that it `force`s and then renames over the final name (`ATOMIC_MOVE`, `REPLACE_EXISTING`). The spec holds: kind (with harness, plan path and ide mode), model, thinking level, nav mode, project, title, run directory, add-dirs, max-time, post-processing budget, the message path and the harness argv. A file at either name that no `launch` event references is a leftover of a launcher that died inside an earlier transaction for the same turn number; since the lock is held and the log has no launch for that turn, replacing it is safe, so a retry reuses the turn number. Once the `launch` line references the spec (with its sha-256) the files are immutable: the turn number is chosen inside the transaction, so no later launch writes them again. `xr recover` deletes leftover `*.tmp` files in run directories. `run-turn <id> <n>` loads the spec named by the `launch` event, refuses with exit 70 when its sha-256 differs, and needs no `start` event to know what to run. It appends `start` in a transaction that first checks the turn is in the launched state; on any other state (already started, ended, lost, cancelled) it refuses with exit 2 and runs nothing, so a lost turn is never revived. The session's `Opening` (Runner.java:104 today puts it in the turn-1 `start`) moves to the turn-1 `launch` event, so a session exists from its launch; legacy turn-1 `start` events with an opening still read. A launcher that dies after the `launch` line and before `systemd-run` leaves a spec, a launch and no unit: observers record `lost`, and `xr recover --resume` relaunches from the spec (1.7).
7. Unit queries use one `systemctl --user show -p LoadState,ActiveState,SubState,Result,ExecMainCode,ExecMainStatus,ExecMainPID,InvocationID <unit>...` call per scan; a unit that never existed or was unloaded reports `LoadState=not-found` and `ActiveState=inactive` with exit 0 (checked on the target machine). The parser is tested against captured outputs.

### 1.4 `xr wait`

1. `xr wait <target>... [--for end|attention] [--any|--all] [--timeout 45m] [--stall 10m] [--json]`. A target is `<id>:<turn>` or `<id>`, which means the session's latest turn at the moment wait starts. A target whose turn does not exist is a usage error (exit 2).
2. A target settles when its turn is terminal. With `--for attention` (the default) it also settles when the turn is stalled; with `--for end` a stall is reported on stderr once and wait goes on. A target that is already settled when wait starts settles at once, so a wait issued after the turn finished never hangs. `--any` (the default) returns when one target has settled, `--all` when every target has.
3. Mechanism: a `WatchService` on the state directory (inotify on Linux) wakes wait on every change to `reviews.jsonl`; a 5 s tick re-queries the units of unsettled targets (to detect lost turns) and the turn log mtimes (to detect stalls). The stall window is 10 minutes by default; `--stall` and `XR_STALL_S` change it. Stall detection applies to harnesses that stream their turn log (claude, codex, omp); zcode writes one final object and agy reports no progress, so their turns are bounded only by max-time, and `--json` says so (`progress: "unobserved"`). No heartbeat events: a heartbeat written by the supervisor would only prove that the supervisor process is alive, which systemd already answers, and would not show that the model is making progress.
4. Exit codes, one table for `wait` and for foreground commands:

| code | meaning |
|---|---|
| 0 | done; plan AGREE |
| 1 | failed: worker status failed, harness non-zero exit, harness-failed, launch-failed, chore verify failed |
| 2 | usage error or refusal before any turn starts |
| 3 | plan REVISE |
| 4 | plan verdict BLOCKED |
| 5 | malformed envelope or verdict |
| 10 | question open |
| 11 | worker status blocked |
| 12 | lost or cancelled |
| 13 | stalled |
| 14 | the wait's own `--timeout` elapsed before the requested aggregation was satisfied |
| 70 | internal error |
| 124 | the turn hit max-time |

5. Terminal status precedence, decided once by the supervisor and stored in `end.status`: timeout; then harness non-zero exit, split in two: harness-failed when the turn log yields no harness session id and no parseable event (the harness never really started, 1.9), else failed, the harness code kept in `end.exit` in both cases; then missing or malformed envelope (malformed); then envelope status failed, blocked or question; then, for done, a chore verify failure (failed: xr's check overrides the worker's done); then the plan verdict (0, 3 or 4); else done. A code review keeps its verdict event and exits 0 on done. Today a review exits with the harness code (ExitCode.java comment, Runner.java:136) and a failed chore with 1; the first moves to `end.exit`, the second keeps code 1.
6. Timeout: when `--timeout` elapses before the aggregation is satisfied (no target settled under `--any`, any target unsettled under `--all`), wait exits 14 whatever the settled targets' codes are, and the output lists every target: the settled ones with their result, the others with their current state. A timeout changes no turn state.
7. Multi-target result: with `--any` the exit code is that of the first settled target in argument order among those settled at return; with `--all` it is the first non-zero code in argument order, else 0. The text output per settled target is Paseo's finish body: `Session <id> (<title>) <reason>.` then the summary, the open questions or the findings; `--json` prints one object per target with id, turn, state, status, exit, questions and verdict.

### 1.5 Concurrency: per-session turns and per-harness slots

1. Per session: a launch (`start` creates the session; `ask`, `reply` and `recover --resume` add a turn) is refused with exit 2 when the session's latest turn is not terminal. The turn number is computed inside the launch transaction and the unit name repeats it, so two racing resumes cannot pick the same turn (today `Commands.ask` computes `nextTurn()` at Commands.java:220, outside any lock).
2. Per harness: the transaction counts the harness's non-terminal turns (after appending `lost` for any whose unit is gone) and refuses with exit 2, naming them, when the count reaches the harness's slot count. Capacity lives in one file, `${XDG_CONFIG_HOME:-~/.config}/xr/slots.properties` (`omp=1`, `codex=2`), read inside the transaction, so every xr process uses the same numbers; the default is 1 per harness, today's rule. agy stays at 1 whatever the file says (its terms ask for human-paced use).
3. A slot is held from the `launch` event to the terminal event, across detach and across xr processes, with no lock file per slot: occupancy derives from the log and systemd, and a dead supervisor frees its slot as soon as an observer records `lost`.
4. Legacy turns (a `start` with no `launch`, written before this phase) count as running only while today's rule holds (`Turn.status`: pid alive and, when recorded, the same start time), so an old live turn still blocks its harness and an old dead one never does.

### 1.6 `xr reply` and questions

1. Open questions are those of the session's latest turn when its `end.status` is question. `xr reply <id> [--turn N] Q1="..." Q2=@file` must answer every open question id exactly once; a missing id, an unknown id, a duplicate, an empty answer, or a reply to a session with no open question is refused with exit 2 before anything is written. `--turn N` guards against staleness: the reply is refused when N is not the turn that asked. Partial answers are not accumulated.
2. In one transaction, reply appends an `answer` event (the turn that asked, the answers) and the next turn's `launch`, then starts the unit with the `<xr-message kind="answer">` message. The answer event closes the questions of that turn for good.
3. `xr ask` on a session whose latest turn asked a question is refused with exit 2 and names `xr reply`.
4. Plan and review sessions: a reply needs no dispositions. Open findings become the findings of the last valid verdict that no later `dispositions` event covers, so the `xr ask` after a question-and-answer exchange asks dispositions only for findings not yet disposed (today `planDispositions` asks for the last verdict's findings on every ask, PlanRounds.java:64 to 66, called from Commands.java:234).

### 1.7 `xr recover`

1. `xr recover` scans every session's latest turn, records `lost` where 1.3 says so, and lists lost, cancelled and legacy dead turns with the command that continues each.
2. `xr recover --finish <id>` handles a lost turn whose supervisor died after the harness finished: it requires the turn's `harness-exit` event and refuses with exit 2 without one, because without a recorded harness exit code xr cannot apply the precedence in 1.4 item 5 and a complete final answer in the log does not prove a zero exit. With it, it runs the supervisor's post-processing (parse, envelope, chore verify, verdict) with the recorded exit code and timeout flag, and appends the `end`, the one transition allowed after `lost`.
3. `xr recover --resume <id>` launches the next turn with "Resume working from where you stopped." through the normal launch path (slots, breaker, idempotency). The harness session id comes from, in order: the `end` and `launch` events; the interrupted turn's log through the harness parser (claude from any event's `session_id`, Claude.java:108; codex from `thread.started`, Codex.java:118; omp and agy from the `init` and `session` events `EventLog` reads); for claude, the `--session-id <uuid>` that xr now passes on turn 1 and records in the `launch` event (`claude --help` lists `--session-id <uuid>`). When none is found (zcode reports its id only in its final object, Zcode.java:138), `--resume` refuses with exit 2 and prints the command that relaunches the brief (`runs/<id>/turn-1-message.md`) as a new session.
4. A lost turn that never reached `start` (the launcher or supervisor died before the harness ran) is relaunched by `xr recover --resume` with its own spec's message instead of the resume text: always as the next turn number, so unit names stay unique: it continues the harness session when an earlier turn has a session id, and otherwise starts a new harness conversation (the harness's first-turn command form, with the nudge) inside the same xr session. The spec file is what makes this possible.
5. Legacy dead turns are listed with their `xr ask` command when the session id is known and are never resumed automatically.

### 1.8 Idempotency

1. `--idem <key>` on `start`, `impl`, `plan`, `chore`, `ask`, `reply` and `recover --resume`. Keys are global to the state directory. The request identity is a sha-256 over the verb, the normalised arguments and the content of the brief or message files.
2. The key is stored in the `launch` event (and in the `answer` event for a reply), appended in the same transaction that checks it and before `systemd-run`, which makes the reservation atomic across processes.
3. The key is checked first, before any other precondition: a known key with the same identity prints the receipt of that launch with its current state and exits 0 without launching (so a retried reply is not refused for having no open question); a known key with a different identity exits 2. A launch whose launcher died after the reservation shows up as lost in the replayed receipt and is never relaunched by a replay; `xr recover` handles it.

### 1.9 Retry breaker

1. Counted failures, per session: `end.status` launch-failed (`systemd-run` non-zero), harness-failed (the harness exited non-zero and its turn log yields no harness session id and no parseable event, so it never really started), and lost (not cancelled). Not counted: worker status failed, blocked or question, malformed, timeout, cancelled.
2. The breaker trips after 3 consecutive counted failures; a turn that ends with any parseable harness result resets the count. The count derives from the log, so it holds across separate xr invocations.
3. A tripped session refuses `ask`, `reply` and `recover --resume` with exit 2, naming the three turns and their `.err` and journal locations. `--reset-breaker` on those verbs appends a `breaker-reset` event in the launch transaction and proceeds.

### 1.10 Legacy log decoding

1. Every shape xr has written still reads (README, Event log). An `end` without `status` derives its status as today: exit 0 is done, anything else failed, and plan and review turns keep their recorded verdict events. A `start` without `launch` is a legacy turn: its liveness is `Turn.status` as today, including an absent `pidStart`, and it never gets a `lost` event.
2. `xr result`, `xr status`, `xr calib` and `xr label` give the same output on a legacy log as before this phase.

### 1.11 Fake harness for end-to-end tests

1. A `fake` harness (`fake:<abs script.json>`), accepted only when `XR_FAKE_HARNESS=1`. Its command is `<java> -cp <jar> xr.harness.FakeWorker <script> <turn> [--resume <session>]`. The script lists one entry per turn: session id, delay, stdout lines to emit, the final envelope or raw final text, exit code, a silence period (for stalls), and `die: supervisor` (SIGKILL its parent `run-turn` while the harness is still running, before or after writing its final answer). Supervisor deaths after the harness has exited come from a test hook in `run-turn`, `XR_TEST_HALT_AT=after-harness-exit|before-end` (`Runtime.halt`), honoured only with `XR_FAKE_HARNESS=1`. FakeWorker exits 1 when `--resume` does not match the scripted session id, which checks the resume plumbing.
2. End-to-end tests run the real launcher, `systemd-run --user`, `run-turn`, event log, `reply`, `wait` and `recover` with `XR_UNIT_PREFIX=xrtest-<random>` and temporary `XDG_STATE_HOME` and `XDG_CONFIG_HOME`. They fail, not skip, when the user manager is not running, since systemd is a requirement.
3. `XR_DRY_RUN=1` keeps its meaning (print the argv, now the `systemd-run` argv followed by the harness argv, and start nothing); it is no longer part of the acceptance.

### 1.12 Skill and protocol

xreview and the lane protocol switch from the questions-file/answer-script pair to envelope questions and `xr reply`; the orchestrator launches with `--detach`, runs `xr wait <id>:<turn>` as a background Bash command instead of sleep loops, and reads the exit code table in 1.4.

### Acceptance

`./mvnw verify` green with these tests:

1. Envelope: one fixture per cell of the matrix, valid and invalid, plus the legacy bare-verdict shape; recorded first-turn and resumed-turn fixtures per harness.
2. Event log: two JVMs appending 1000 events each through `transaction` produce 2000 parseable lines; a log ending in a torn line followed by an append keeps the new event and skips one line; an unterminated last line produces no warning; a torn batch line (answer and launch; verdict and end) contributes none of its events, so the questions stay open and the turn stays unended.
3. State machine and units: `systemctl show` parser fixtures for active, failed and not-found units; every transition in 1.3 accepted and every other one skipped; terminal status precedence including harness-failed against an ordinary non-zero exit with a parseable log.
4. End to end with the fake harness: question, reply, done; a plan session with question, reply, REVISE, then an ask that needs dispositions only for undisposed findings; supervisor killed before the final answer gives lost and exit 12, then `recover --resume` continues the session; supervisor killed after `harness-exit` with a zero exit, then `recover --finish` records done; a stall gives exit 13 with `--for attention`; max-time gives 124; an interrupted first turn with no session id makes `--resume` refuse with the relaunch command; a launcher killed after the `launch` line and before `systemd-run` gives lost, `run-turn` invoked by hand on that lost turn exits 2 and runs nothing, and `recover --resume` launches the next turn number from the lost turn's spec; a launcher killed after writing the spec, and again after writing the message, before the `launch` line leaves leftovers that the retried launch replaces under the same turn number; a fake that writes a complete done envelope and then exits non-zero ends failed, and after a supervisor kill between `harness-exit` and `end`, `recover --finish` records failed, while a supervisor kill before `harness-exit` makes `recover --finish` refuse; `xr cancel` gives exit 12 and the slot stays taken until the unit has stopped, a cancel racing a normal end leaves the end; a cancel during post-processing (after `harness-exit`, with a slow scaled acceptance command) gives cancelled with the `harness-exit` kept, and a cancel recorded just before the supervisor's `harness-exit` keeps both events, in either order, with `recover --finish` refusing the cancelled turn; a worker that ends at its time limit followed by an acceptance command longer than the scaled 2-minute margin still records the chore verdict.
5. Concurrency: two concurrent `ask` on one session launch one turn and refuse the other; slot count 1 with two sessions refuses the second; slot count 2 admits both; a lost turn frees its slot.
6. Idempotency: two concurrent processes with the same key launch one unit and both print its receipt; the same key with a different message exits 2; a replayed reply after the turn launched returns the receipt.
7. Breaker: three harness-failed turns across three xr invocations trip it; `--reset-breaker` clears it; a worker failed status does not count.
8. Legacy: a mixed log (pre-phase events, then new events) gives the same `result`, `status` and `calib` output for the old sessions as the current release.
9. Wait: already-settled targets return at once; `--any` and `--all` exit codes follow argument order; `--timeout` exits 14, including an `--all` wait with one target settled and one running.

## Phase 2: Claude Code integration

Status 2026-11-10: done on branch xr-phase2, with the deviations noted per item.

1. Profiles (`profiles.json`, `xr profiles`): named model+effort bundles with notes (Paseo). peer-guard's model/effort gate accepts a profile named in the command instead of an AskUserQuestion each launch. Done: `--profile` on start, impl, plan, chore and ask; `xr profiles [--json]` with each profile's `xr calib` figures for its harness, model and kinds, summed over effort levels; the seed in dotfiles counts the last 30 days of real usage. Deviation: on `ask` a profile must run the session's own model and sets only the thinking level.
2. Claude Code subagents as participants: a brief template that ends with the envelope contract, and an `xr-bridge` mod that validates the envelope in an Agent tool result, records it as an xr session (`harness=cc-subagent`) so `xr calib` and labels cover subagents, and shows a band when any xr session needs attention. Done: `xr template subagent`, the `<xr-envelope-contract kind="..."/>` marker, `xr record`, `xr envelope-check -`, `xr list --json` and the xr-bridge mod. Deviations: launches record the Claude Code session (`orchestrator`) so the band shows only the sessions of the session that launched them; a background subagent's report is read at its `turn.complete` (its Agent tool result is only a launch receipt), so its malformed-envelope notice rides the orchestrator's next tool result instead of the Agent result; the subagent's model and effort come from its first model request (`turn.step`), and a report whose effort is unknown is checked but not recorded.
3. Templates from Paseo's skills: a zero-context handoff brief (task, context, files, state, tried, decisions, acceptance, constraints; "investigate-only means do not edit"), an advisor (different model family, analysis-only suffix), and `xr committee` (two harnesses, same brief, then one cross-rebuttal round each). Done: `xr template handoff|advisor|subagent` and `xr committee --profiles a,b`. Deviation: the committee takes two profiles rather than two harnesses (two profiles of one harness need two slots), and skips the rebuttal round when both first verdicts are AGREE.
4. `xr tail <id> --limit N`: a condensed digest of a running turn's tool calls and messages, for checking progress without reading raw logs. Done, for the latest turn of any session.

## Phase 3: continuous improvement and lanes

Status 2026-11-10: items 1 to 3 done on branch xr-phase3, with the deviations noted per item; item 4 not started.

1. Friction log: xr appends `friction` events for malformed envelopes, stalls, timeouts, lost turns, breaker trips, unanswered questions, usage errors (exit 2) and internal errors (exit 70); the xr-bridge mod adds Claude-side friction (peer-guard denials of xr commands, xr commands the orchestrator retried). Done, plus refused replies, `xr friction add` for the mod and `xr friction resolve` for fixes. Deviations: the events go to `friction.jsonl` beside `reviews.jsonl`, under the same lock, so the event log keeps only what the turn state machine reads and an older xr never warns about an event kind it does not know; unanswered questions are computed when health reads the log (past one hour, `XR_UNANSWERED_S`) and never written; each occurrence carries a fingerprint (kind and a hash of the normalised detail) for grouping; the mod also records an xr Bash command that exited 2 (`cli-usage`), which xr drops when it recorded the same failure itself within 2 minutes.
2. `xr health`: friction counts by kind and harness over 7 and 30 days, the trend against the previous period, and `xr calib`'s reviewer table. Done as `xr health [--days 7] [--json]`, with the top fingerprints, an example and their sessions, resolved fingerprints hidden until they recur (regressed), and an `alert` list for the band. Deviation: one window chosen with `--days` instead of fixed 7 and 30 days; friction starts with this release, so earlier malformed, timed-out and lost turns in `reviews.jsonl` are not counted.
3. `/xr-improve` skill: reads `xr health` and the new friction items, picks the top item with a reproducible case, writes the fix through `xr impl` (a model other than the orchestrator), gates it with `./mvnw verify` and an `xr start` review from a third model, and commits on a branch with the friction ids in the message. The session-start band from the xr-bridge mod points at it when new friction passes a threshold. Done in dotfiles (`home_dir/.claude/skills/xr-improve`, the xr-bridge session-start band). Deviations: a small fix may go to a Claude Code subagent (`xr template subagent`) instead of `xr impl`; the merge to master waits for the user's yes, then `xr friction resolve` records the fix commit; the band shows when `xr health --json` names any alert (3 or more occurrences of an unresolved fingerprint in 7 days, or a regression).
4. Lanes: `start-lane.sh` becomes `xr impl --worktree --detach` plus the lane's setup hook; `lanes.sh`'s queue becomes `tasks.jsonl` with deps and `xr ready` (Orca's DAG and stuck detector), only if the queue is still in use then.

## Not taken

Daemons of xr's own, heartbeat events, pid-start-time liveness for new turns, PTY management, screen-state rules, OSC sequences, desktop/mobile UIs, relays, automations/cron (Claude Code's `/loop` and `/schedule` cover it), group fan-out, non-Linux platforms.
