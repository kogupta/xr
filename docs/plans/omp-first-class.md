# xr as a first-class part of OMP

Status: proposed, 2026-11-20, revision 6 after plan review rounds 1 to 5 (native gpt-6.2-astra subagent). No code changed yet.

## Goal

An Opus orchestrator in OMP drives xr review and implementation loops without the user restating "iterate until resolved". It sees each settled xr turn in its own context, it cannot bypass xr session ownership by accident, model choice goes through profiles, and the plan and code review loops are enforced by xr exit codes rather than prose.

## User decisions (2026-11-20)

- D1. Planning: Opus (the OMP orchestrator) writes plans, and codex gpt-6.2-astra reviews them with `xr plan`. Reverse mode: astra writes the plan in an `xr impl` session, and Opus reviews it with `xr plan` on the claude harness.
- D2. Implementers run as `xr impl` sessions, never as OMP task subagents. Implementer models: haiku, sonnet (claude harness), sol, terra, luna (codex harness).
- D3. Code reviewer: Opus, as an xr session on the claude harness (`xr start`), separate from the orchestrator.
- D4. Haiku guard: haiku is refused for implement, fix, diagnose and similar judgement work, as peer-guard's `NOT_HAIKU_DESC` does in Claude Code.

## Relation to `opus-orchestrator-topology.md`

This plan applies that plan's Decisions where they agree with D1 to D4, and replaces its steps 1 and 2 (profiles and skill defaults). It differs in one point: that plan has one implementer (`impl-6.2`); D2 allows five. From its step 5 it pulls forward only two items, review verdict exit codes and mandatory review dispositions, because the OMP loop needs them. Its other step 5 items (`--pair`, `--node`, `xr gate`, `xr export`, stalemate exit 15, `--ruling`, assessment snapshots) and steps 6 to 9 stay there, unchanged. This plan does not change the `reviews.jsonl` format.

## Out of scope

- OMP task subagents as xr participants (`xr record --harness omp-subagent`): D2 makes it unnecessary.
- `xr committee` and `xr transfer` for the agent. Committee's rebuttal round calls `Commands.ask` (`cli/Committee.java:98`), which runs `Ownership.require` (`session/Launcher.java:108`), and the bridge unsets `XR_GENERATION` on launches (`xr-bridge.ts:126`), so an owned committee would likely fail at the rebuttal. Transfers are a coordinator workflow (README, "Orchestrator ownership"). No flow in D1 to D3 uses either; the user runs them from a shell when needed.
- Making `/xr-improve` (`~/.claude/skills/xr-improve`) visible to OMP.
- Custom message renderers and new slash commands beyond `/xrstatus`.
- Changes to the Claude Code mods in `dotfiles/home_dir/.claude/mods/`.

## Repositories, order and commits

| Step | Repo | Paths | Commit |
|---|---|---|---|
| 1 | local-ai-tools (`~/depot/personal/local-ai-tools`) | `tools/xr/src/main/java/xr/...`, `tools/xr/src/test/java/xr/...`, `tools/xr/README.md` | one commit |
| 2 | dotfiles (`~/depot/personal/dotfiles`) | `home_dir/.config/xr/profiles.json` (symlinked from `~/.config/xr/profiles.json`) | one commit |
| 3 | local-ai-tools | `extensions/omp/xr-bridge.ts`, `extensions/omp/xr-bridge.test.ts`, `package.json`, `bun.lock` | one commit |
| 4a | dotfiles | `home_dir/.agents/skills/xr/SKILL.md` (symlinked from `~/.agents/skills/xr`) | one commit |
| 4b | local-ai-tools | `skills/xr-omp/SKILL.md` (symlinked from `~/.agents/skills/xr-omp`) | one commit |

Do the steps in this order: step 3 reads the `verdict` and `model` fields step 1 provides and its smoke check uses a profile step 2 adds; step 4 documents steps 1 to 3. Each commit message describes the change only.

## Step 1: xr protocol changes (Java)

All paths below are under `tools/xr/src/main/java/xr/`.

### 1a. Code review verdicts set the exit code

`session/Outcomes.java:28-30`, in `exitCode`: a DONE turn maps its verdict to an exit code only for `Kind.Plan`. Make the same mapping apply to `Kind.Review`:

```java
case DONE -> r.kind() instanceof Kind.Plan || r.kind() instanceof Kind.Review
        ? h.verdict(r.id(), t.n()).flatMap(xr.state.Event.Verdict::valid).map(v -> PlanVerdict.exitCode(v).code).orElse(ExitCode.MALFORMED.code)
        : ExitCode.OK.code;
```

Do not change `legacyExit` (lines 42-47): turns that ended before units keep their recorded exit. `Committee.verdictExit` (`cli/Committee.java:125-134`) computes its own codes and needs no change.

Every command that returns `Outcomes.exitCode` changes with it, and that is the intended contract: a review turn now reports its verdict the way a plan round already does.

| Command | Where | New exit for a done review turn |
|---|---|---|
| `xr wait` | `cli/Turns.java` (wait) | 0 AGREE, 3 REVISE, 4 BLOCKED, 5 missing/malformed verdict |
| foreground `xr start`, `xr ask`, `xr reply`, `xr recover --resume` | `cli/Turns.java:76-77` (`Waiter.await` when not detached) | same |
| `xr recover --finish` | `cli/Turns.java:347` | same |
| `xr record --kind review` | `cli/Record.java:93` | same; a recorded plan report already exits 3 on REVISE today |

For `xr record`, exit 3 or 4 means "recorded; the report's verdict is REVISE/BLOCKED", not a recording failure. A successfully recorded report, whatever its verdict, prints `Session <id> ...` on stdout. A refused or failed recording exits 2 or 70 with the error on stderr and no session id (`cli/Record.java:45-46`, `Xr.java:78-81`). The Claude Code xr-bridge mod reads the id from stdout (`dotfiles/.../xr-bridge/hooks/bridge.ts:113-115`, `recordedId`) and ignores the exit code of `xr record` (`register.tsx:169-170`), so it is unaffected.

### 1b. The `next` hint covers reviews

`session/Outcomes.java:126`, in `next`: the "xr ask ... @<file with ## Dispositions for ...>" hint is printed only for plans. Change the condition to `(r.kind() instanceof Kind.Plan || r.kind() instanceof Kind.Review) && !open.isEmpty()`.

### 1c. Review follow-ups must dispose of open findings

`plan/PlanRounds.java:99-103`, `reviewDispositions`: today the `## Dispositions` section is optional. Make it required whenever the review has open findings, which is what `dispositions` (line 29) already enforces:

```java
/// The dispositions of an `ask` on a code review: like a plan round, every open finding of the last valid verdict needs one line.
public static List<Disposition> reviewDispositions(History history, Review review, String message) {
    return dispositions(message, history.openFindings(review.id()));
}
```

A review whose last verdict is AGREE has no open findings, so a free-form follow-up still works there. Committee rebuttals skip dispositions at `cli/Commands.java:323` (`rebuttal.isPresent()`) and stay unaffected. Challenging a finding becomes a disposition line, `F3: rejected - <counter-evidence>`, plus any free text above the heading; step 4a updates the skill.

### 1d. `xr list --json` reports the latest verdict

`session/Attention.java:73-97`, `json`: add one field right after `next` (line 87):

```java
m.put("verdict", t.phase() == Turn.Phase.ENDED
        ? h.verdict(r.id(), t.n()).map(v -> v.valid().map(pv -> pv.decision().name()).orElse("MALFORMED")).orElse(null)
        : null);
```

Values: `"AGREE"`, `"REVISE"`, `"BLOCKED"`, `"MALFORMED"`, or `null` (not ended, or a turn with no verdict, such as an impl turn). `PlanVerdict.decision()` is at `plan/PlanVerdict.java:77`; the same `.name()` use is at `plan/PlanVerdict.java:116`. The `model` field already exists (line 80). Update the class comment of `Attention` if it lists fields.

### 1e. Friction names the OMP orchestrator

`friction/FrictionLog.java:99-102`, `orchestrator()`: return `CLAUDE_CODE_SESSION_ID` when set and non-blank, else `XR_OWNER` when set and non-blank, else empty. Update its doc comment and the field comment at `friction/Friction.java:30` ("the Claude Code session that ran the command" becomes "the orchestrator that ran the command: CLAUDE_CODE_SESSION_ID, else XR_OWNER"). Do not change `Launcher.orchestrator()` (`session/Launcher.java:51-54`): ownership already identifies OMP sessions.

### 1f. Documentation

In `tools/xr/README.md`:
- Exit codes table: row 0 reads "done; plan or review verdict AGREE", row 3 "plan or review verdict REVISE", row 4 "plan or review verdict BLOCKED". Under the table, add: "`xr record` and `xr recover --finish` use the same codes for the turn they record or finish; for `xr record`, 3 and 4 report the recorded verdict, not a failed recording."
- "Review findings and calibration", first paragraph: replace "A review that ends done exits 0 whatever its verdict" with the 0/3/4/5 mapping, and replace "`xr ask` on a review may carry a `## Dispositions` section; when it does, it must cover every open finding" with "an `xr ask` on a review with open findings must carry a `## Dispositions` section covering each of them, as for plans".
- "Claude Code integration", the `xr list --json` sentence: add `verdict` to the listed fields.
- "Friction and health": where it says friction records "the Claude Code session that ran the command", say "the orchestrator (CLAUDE_CODE_SESSION_ID, else XR_OWNER)".

In `cli/Commands.java`, check the usage text near lines 94-124 for any statement about review exits or review dispositions and update it the same way.

### Step 1 tests

Tests live in `tools/xr/src/test/java/xr/`. Follow the style of neighbouring tests.

- `session/EndToEndTest.java`: the plan-round test near lines 305-327 drives a fake harness through REVISE, a refused `xr ask` without dispositions (exit 2) and an accepted one. Add the same sequence for `xr start` (a code review): a REVISE turn makes `xr wait` exit 3; `xr ask <id> "no dispositions"` exits 2 and launches no turn; an ask with a `## Dispositions` section covering the open finding launches; an AGREE turn exits 0; a BLOCKED verdict exits 4.
- `session/AttentionTest.java`: `json` gives `verdict` `"REVISE"` for an ended review turn with a REVISE verdict, and `null` for a running turn.
- `cli/RecordTest.java:57-60` (`aValidReviewIsADoneSessionWithItsVerdict`) asserts exit 0 for a recorded REVISE review. Change it to assert exit 3, and keep its assertions on the persisted result (`state` `"done"`, `attention` null, the "ended its review: REVISE" line), so the test proves the report was recorded and only the exit changed.
- `cli/FrictionCliTest.java`: `XrProcess.run` (`cli/XrProcess.java:24-46`) always sets `CLAUDE_CODE_SESSION_ID`. Add a test that runs `xr friction add --kind cli-usage --detail x` with env `CLAUDE_CODE_SESSION_ID=""` and `XR_OWNER=omp-1`, then asserts the recorded occurrence's `orchestrator()` is `Optional.of("omp-1")`.
- Any other existing test that expects a done review with a REVISE or BLOCKED verdict to exit 0, or that sends a review `xr ask` without dispositions while findings are open, tests the old contract: update its expected exit, and keep or add an assertion on what was persisted.

Acceptance: `./mvnw verify` in `tools/xr` passes.

## Step 2: profiles (`dotfiles/home_dir/.config/xr/profiles.json`)

Model ids are from `xr models --harness claude` and `xr models --harness codex` (2026-11-20). Add:

| name | model | thinking | kinds | notes |
|---|---|---|---|---|
| `review-opus` | `claude:opus` | `high` | `["review", "plan"]` | Standing code reviewer (D3), and the plan reviewer in reverse mode (D1). |
| `plan-review-6.2` | `codex:gpt-6.2-astra` | `medium` | `["plan"]` | Standing plan reviewer (D1). |
| `plan-review-6.2-high` | `codex:gpt-6.2-astra` | `high` | `["plan"]` | Plan reviewer for a plan that changes a persisted format, a protocol between components, a production deploy or a data migration. |
| `plan-author-6.2` | `codex:gpt-6.2-astra` | `medium` | `["impl"]` | Writes a plan file in reverse mode (D1); edits only the plan file the brief names. |
| `impl-sonnet` | `claude:sonnet` | `medium` | `["impl"]` | Implementer for well-specified nodes; claude harness, shares the claude slot with review-opus. |
| `impl-haiku` | `claude:haiku` | `medium` | `["impl"]` | Mechanical impl only (build, test, rename, move, transcribe); the OMP bridge refuses judgement titles and follow-up asks (D4). |
| `impl-terra` | `codex:gpt-6.1-terra` | `medium` | `["impl"]` | Implementer for well-specified nodes. |
| `impl-luna` | `codex:gpt-6-luna` | `medium` | `["impl"]` | Implementer for small, well-specified nodes; edits code. Distinct from impl-luna-build, which edits nothing. |

Keep `impl-6.2` (sol) and `impl-luna-build` (luna, build-only lane) unchanged. The existing `opus` profile (`claude:opus` medium, review and plan) stays as the committee member. Rewrite notes that claim a standing or default role the decisions no longer give: `review` ("Default code reviewer"), `review-high` ("standing code reviewer"), `plan-review` ("Default plan reviewer"), `plan-review-high` ("standing plan reviewer"), `impl` ("Default implementer"), `review-6.2` ("standing reviewer ... for each code or plan review"). Keep each note's usage figures; remove only the standing/default claim. `impl-6.2` keeps "standing implementer".

Acceptance: `xr profiles --json` runs without error; `jq` over it shows each new profile with exactly the model, thinking and kinds of the table; `impl-luna-build` still has kinds `["impl"]` and its build-only note; and only `review-opus`, `plan-review-6.2` and `impl-6.2` notes claim a standing role.

## Step 3: OMP bridge (`extensions/omp/xr-bridge.ts`)

### 3a. Typings

`package.json` pins `@oh-my-pi/pi-coding-agent` `18.0.4` and no `node_modules` is installed. The running OMP is 19.0.0 (`omp --version`), and the 19.0.0 typings define `session_stop`, `SessionStopEventResult` and `sendMessage`'s `deliverAs: "aside"`. Set the devDependency to `19.0.0`, run `bun install` in the repo root, and commit the updated `bun.lock`. Baseline: `bunx tsc --noEmit` must pass on the unchanged extension first; fix only errors the version bump causes in `extensions/omp/xr-bridge.ts`, and report errors in other files without fixing them.

### 3b. Session rows

Add `verdict: string | null` and `model: string | null` to `XrSession` (line 3) and to `parseSessions` (lines 31-40), each `typeof row.x === "string" ? row.x : null`. In `formatSessions`, print ` verdict=<v>` after the state when it is non-null.

### 3c. Argument parsing that matches xr

xr parses flags in `cli/Flags.java:30-50` (`read`): a token starting with `--` is a flag; `--name=value` sets a value; a name in `SWITCHES` (`json`, `refresh`, `detach`, `reset-breaker`, `any`, `all`, `attention`, line 11) is a switch; any other flag takes the next token as its value even when that token starts with `--`; a value flag with no next token is an error; later values replace earlier ones; every other token is positional. Port this as `parseXrArgs(args: string[]): { verb: string; named: Map<string, string[]>; positional: string[] }`, keeping every value of a repeated flag, and throwing `Error("flag --<name> needs a value")` for a trailing value flag. Add `flag(parsed, name): string | undefined`, which throws `Error("--<name> given more than once; give it once")` when the flag has more than one value.

`xr_run` parses the original `args` once, before any check or exec, and every guard below reads `--model`, `--thinking`, `--profile`, `--title`, `--finish` and `--resume` through `flag` and targets through `positional`. A repeated guarded flag is refused rather than checked against a value xr would not use, and a malformed argv is refused before anything runs.

### 3d. Mutation target must equal `sessionId`

Today `xr_run` checks that `sessionId` is owned (lines 127-135) but executes `args` independently, and `Ownership.require` returns at once for an unowned session (`state/Ownership.java:47`). So `sessionId=A` with `args=["cancel","B"]` mutates B. Add `targetOf(parsed): string | undefined`, using xr's own positional rules:

- `ask`: exactly two positionals, target `positional[0]`. `xr ask` with one positional treats it as the message and picks the latest session (`cli/SessionArgs.java:72-75`, `state/History.java:78`), so one positional has no explicit target.
- `reply`: at least two positionals, target `positional[0]` (`cli/Turns.java:142-143`).
- `cancel`: exactly one positional, the target (`cli/Turns.java:254`).
- `label`: at least two positionals, target `positional[0]`.
- `recover`: `flag(parsed, "finish") ?? flag(parsed, "resume")`. A bare `recover` sweeps every session and deletes leftover `*.tmp` files in every run directory (`cli/Turns.java:288-295`); it is operator maintenance. `xr_run` refuses it with `Error("bare xr recover is operator maintenance; find lost turns with xr list --json --owner and use recover --finish <id> or --resume <id>, or ask the user")`.

For a mutation, throw before any exec when `targetOf` is undefined (`"xr <verb> needs exactly its session id as the target"`) or differs from `sessionId` (`"xr <verb> targets <t> but sessionId is <s>"`). Then run the existing ownership check on that id.

### 3e. Launches are always detached, and the bridge watches the receipt

Turn-starting commands are `start`, `plan`, `impl`, `chore`, `ask`, `reply`, and `recover --resume`. Without `--detach`, xr blocks in `Waiter.await` until the turn ends (`cli/Turns.java:76-77`). For those commands only, when `parsed.named` lacks `detach` or `json`, insert the missing switches immediately after the verb (`[verb, "--detach", "--json", ...rest]`): a switch token right after the verb can never be read as another flag's value. The original argv was already validated by 3c, so a trailing `--title` with no value is refused before this point. Do not add the switches to `cancel`, `label`, `recover --finish`, or read-only commands.

After a turn-starting command exits 0, parse stdout as the receipt `{id, turn, unit, state, next}` (README, "Commands", last paragraph). When it parses and the session has watchers (3g), call `watch(ctx, owner, id, turn, "attention")` (3f) at once, even if `state` is already terminal: a fast turn can end before any `xr list`, and `refresh` would never watch it.

Append one line to the tool result text:
- with watchers: "The bridge will post an xr-settled message when <id>:<turn> settles (in plan mode it arrives with your next turn); do not wait for it."
- without: "No bridge watcher in this session: run `xr wait <id>:<turn>` through bash with async: true and timeout: 0. On exit 13 (stalled), run `xr status <id>`, then `xr wait <id>:<turn> --for end` the same way."

### 3f. `watch`: wake on settle, including stall then completion

Move the watcher out of `refresh` (lines 71-90) into `watch(ctx, owner, id, turn, mode: "attention" | "end")`. Invariant: every turn this bridge process starts watching gets its terminal worker result delivered to its owner exactly once, unless the xr session is confirmed no longer owned or fenced. A target is the triple (owner, id, turn); its base key is `${owner}:${id}:${turn}`. State, all keyed by owner so it survives switching away from a session and back:

- `watchers: Map<string, { controller: AbortController; mode: "attention" | "end" }>`, base key: at most one active waiter per target.
- `armed: Map<string, { owner: string; id: string; turn: number }>`, base key: every target this process has watched (from a receipt or from `refresh`), with its own turn number.
- `delivered: Set<string>`, base keys whose terminal worker result was delivered or that were confirmed ineligible.
- `stallDelivered: Set<string>`, base keys whose stall message was delivered.
- `warned: Set<string>`, base keys whose wait failure was already shown to the user, so a persistent failure warns once.

`stopWatchers` (session switch, branch, shutdown) aborts and clears `watchers` only. Remove `notified` (lines 58, 62, 74, 80): `delivered` replaces it.

`release(base, controller)` deletes `watchers.get(base)` only when its `controller` is that controller; every step below that removes a waiter uses `release`, never a plain delete, so a stale handler cannot remove a newer waiter installed under the same key.

`watch` records the target in `armed`, then returns when the base key is in `watchers` or `delivered`. Otherwise it stores a new controller and mode under the base key and runs `xr wait <id>:<turn> --for <mode>` (no `--json`: plain output is `Outcomes.describe`, `session/Outcomes.java:67-86`, with summary, questions, verdict, findings and a `next:` line), timeout 8 hours, with that controller's signal. Every step of the completion handler starts by checking that `watchers.get(base)?.controller` is its own controller; when it is not, the handler returns without touching any state. Then:

1. Wait failure: `result.killed` true, a thrown error, or an exit that is not a worker outcome: 2 (refused), 14 (wait timeout), 70 (xr internal error), or any code outside the worker set below. `release`. When not aborted, `ctx.sessionManager.getSessionId() === owner`, and the base key is not in `warned`, call `ctx.ui.notify("xr watcher for <id>:<turn> stopped: <reason>; the bridge retries on the next refresh; /xrstatus shows the session", "warning")` and add the key to `warned`. Nothing re-arms the target immediately: it stays in `armed`, and the next `refresh` (a launch, `agent_end`, `session_start`, a switch or branch) re-arms it. Refreshes are event-driven, so a persistent failure retries at most once per such event, never in a tight loop. A failure is never a delivered result, and there is no retry cap: the delivery invariant holds whenever xr recovers.
2. Worker outcome: exit 0, 1, 3, 4, 5, 10, 11, 12 or 124 (terminal), or 13 (stalled). When the controller is aborted or the active OMP session is not `owner`, `release` and stop; `refresh` re-arms the target when the owner's session is active again.
3. Ownership recheck (README, "Orchestrator ownership": turn lifecycle events continue while a session is fenced or after it moves): `await owned(...)`. When the list throws, treat it as a wait failure (step 1). After the await, check again that this handler's controller is the current one (if not, return without touching any state), that it is not aborted and that the active OMP session is still `owner` (if not, `release` and stop without sending or marking anything). When the list has no row with this `id`, `owner === owner` and no `pendingTransfer` (a terminal row counts), add the base key to `delivered`, `release`, and send nothing.
4. Exit 13 (stalled, attention mode only): send the settled message unless the base key is already in `stallDelivered`; add it to `stallDelivered`; `release`; call `watch(ctx, owner, id, turn, "end")`. A stall never hides the later completion of the same turn, and only one waiter exists for the target at any time.
5. Terminal exit: send the settled message, add the base key to `delivered`, `release`, then `void refresh(ctx)`.

`refresh` (still guarded by line 65) first snapshots the reconcilable targets: the targets in `armed` whose `owner` is the active session and whose base key is in neither `watchers` nor `delivered`, at the moment before it calls `xr list`. It then lists the owned rows once and does two separate passes:

- Reconcile the snapshot: for each snapshotted target whose base key is still in neither `watchers` nor `delivered`, call `watch` with the target's own turn. The row with the target's `id` is used only to see the session's current ownership: when no owned row has that `id`, or the row has a `pendingTransfer`, add the base key to `delivered` instead (confirmed ineligible). Only snapshotted targets are judged by absence, so a target armed after the list call started (a receipt that arrived while the list was running) is never suppressed by a list taken before its session existed; the next `refresh` reconciles it. The target's turn is never replaced by the row's `turn`, because `xr list` reports only the latest turn (`session/Attention.java:74`); a target whose session has moved on to turn 2 still gets its turn 1 result. `xr wait <id>:<turn>` on an ended turn returns at once with that turn's exit and description.
- Discover new turns: for each row with a non-null `turn` whose base key is not in `armed`, call `watch` when its `state` is `running`, `launched` or `stalled`. Terminal rows this process never watched are not armed: old sessions do not flood a new OMP process with messages.

In both passes the mode is `"end"` only when the base key is in `stallDelivered`, else `"attention"`. A newly discovered stalled turn therefore gets an attention wait, which returns 13 at once and delivers the stall message (step 4) before the end wait starts.

The settled message:

```ts
pi.sendMessage({
	customType: "xr-settled",
	content: settledText(id, turn, result.code, result.stdout),
	display: true,
	attribution: "agent",
}, { deliverAs: "aside", triggerTurn: true });
```

`settledText(id: string, turn: number, code: number, stdout: string): string` is an exported pure function returning:

```
xr <id>:<turn> settled with exit <code> (<meaning>).
<stdout, trimmed, at most 4000 characters, with "… (truncated; run xr result <id>)" appended when cut>
Follow the xr-omp skill for this exit code.
```

`<meaning>` comes from a constant map copying the README exit table: 0 "done or AGREE", 1 "failed", 2 "refused", 3 "REVISE", 4 "BLOCKED", 5 "malformed envelope or verdict", 10 "worker asked questions", 11 "worker blocked", 12 "lost or cancelled", 13 "stalled; the bridge keeps waiting for its end", 14 "wait timeout", 70 "xr internal error", 124 "turn hit max-time"; any other code gives "unknown".

### 3g. Where waking works

- A session has watchers when `ctx.hasUI && ctx.agent.kind === "main"` (the existing line 65 condition). `watch`, `refresh` and the 3e result line all use this one predicate.
- Plan mode in such a session keeps its watchers. OMP folds an `aside` message into context instead of starting a turn there (`types.ts:2162-2164` in 19.0.0), so the settle arrives with the next turn. The result line says so; this plan does not bypass it.
- Subagents and headless modes (print, JSON, RPC without UI) have no watchers. The result line tells the agent to wait through bash with `async: true` and `timeout: 0`: OMP's default bash timeout is 300 seconds (`src/tools/tool-timeouts.ts:11` in 19.0.0), shorter than most turns, and `timeout: 0` disables it. The bash guard (3h) allows `xr wait`.

### 3h. Bash guard

Register `pi.on("tool_call", ...)`. When `event.toolName === "bash"` and `event.input.command` is a string, split it into segments and check each segment that runs xr:

- Splitting: port `words` and `parseCommand` from `dotfiles/home_dir/.claude/mods/peer-guard/hooks/rules.ts` (lines 5-83: segments split on `|`, `||`, `&&`, `;`; quotes honoured; heredoc bodies removed). Copy them into the bridge as plain functions; do not import across repos.
- Per segment: skip leading `NAME=value` words and the wrappers `env`, `sudo`, `time`, `command`, `nice`, `timeout` (for `timeout`, also skip its duration argument). The segment runs xr when the program's basename is `xr`.
- Verb in `LAUNCH`, or `ask`, `reply`, `cancel`, `label`, or `recover --finish`/`--resume`: return `{ block: true, reason: "xr <verb> must go through the xr_run tool, which applies this OMP session's ownership; read-only xr commands may still use bash." }`.
- Bare `recover`, `committee` or `transfer`: return `{ block: true, reason: "xr <verb> is not available to the agent in OMP; ask the user to run it from a shell." }`.

Read-only verbs (`list`, `status`, `result`, `tail`, `wait`, `profiles`, `models`, `health`, `calib`, `template`, `verdict-check`, `envelope-check`) stay allowed. Record each block as friction (3l, kind `guard-denial`). The guard is against accidents, not a security boundary: `eval` scripts can still run xr.

### 3i. Profile guard

For a turn-starting command other than `reply`: if `flag(parsed, "model")` or `flag(parsed, "thinking")` is defined, the launch names a raw model or level.

- `ctx.hasUI` false: throw `Error("xr launches take --profile; a raw --model/--thinking needs the user's confirmation, which this session cannot ask")`.
- Else `await ctx.ui.confirm("xr raw model", "Launch xr <verb> with --model <m> --thinking <t> instead of a profile?")`; throw `Error("user declined the raw xr model; use --profile (xr profiles lists them)")` when it returns false.

Record a refusal as friction (kind `guard-denial`).

### 3j. Haiku guard (D4)

Haiku is matched by `/haiku/i` on a model string.

- `impl` launch: the model is `flag(parsed, "model")`, or with `flag(parsed, "profile")` the `model` of that profile in `xr profiles --json` (an array of objects with `name`, `model`, `thinking`, `kinds`, `notes`; `cli/Profiles.java:179-183`). When the profiles call fails, its JSON does not parse, or the named profile is absent, throw `Error("cannot resolve xr profile <p>; refusing the impl launch")`: the guard fails closed. For a haiku model: no `--title` throws `Error("a haiku impl needs a --title naming mechanical work (build, test, rename, move, transcribe); judgement work goes to another implementer")`; a title matching `/^\s*(?:[\w.-]+:\s*)?(implement|finish|port|fix|refactor|review|design|write|analy[sz]e|investigate|diagnose|debug|decide|plan)\b/i` (peer-guard `rules.ts:308`) throws `Error("haiku is not given implement, fix or diagnose work (title: <title>); pick sonnet, sol, terra or luna")`.
- `ask` on a haiku session: an ask keeps the session's model (`cli/Profiles.java:129`), so gate failures and review fixes sent with `ask` would give haiku judgement work. When the owned row of the target session (listed by the 3d ownership check) has a haiku `model`, throw `Error("haiku sessions take no follow-up work; start a new impl with impl-sonnet, impl-6.2, impl-terra or impl-luna, briefed from xr template handoff")`. `reply` (answering the worker's own questions) stays allowed.

Record a refusal as friction (kind `guard-denial`).

### 3k. Allowlist

`READ` (line 20): add `list`, `template`, `verdict-check`, `envelope-check`; remove `wait`. `MUTATE` keeps `recover`, with 3d refusing the bare form. Update the unsupported-command error text (line 123) and the tool description (line 113) to match, and add to the description: "Turn-starting commands always run detached; the bridge posts an xr-settled message when a turn you own settles."

### 3l. Friction from the OMP side

Add `recordFriction(kind: "guard-denial" | "cli-usage", detail: string, owner: string, cwd: string, sessionId?: string): Promise<void>`. It runs `env XR_OWNER=<owner> xr friction add --kind <kind> --detail <detail> [--session <id>]` through `pi.exec` with a 15-second timeout and swallows every error. Call it:

- from every refusal in 3c, 3d, 3h, 3i and 3j, before throwing or returning the block (detail: the refusal message);
- after `xr_run` runs xr and the exit code is 2 (detail: the first non-empty line of stderr, else of stdout; `--session` when `sessionId` was given). xr de-duplicates a `cli-usage` that matches its own recorded usage error (`cli/Frictions.java:24,116`), which works for OMP once step 1e makes the orchestrator `XR_OWNER`.

### 3m. Health in the status line

On `session_start`, when `ctx.agent.kind === "main"` and `ctx.hasUI`, schedule `xr health --json` (timeout 5 seconds) with `ctx.setTimeout(..., 0)` so the handler does not wait for it. When the JSON parses and its `alert` field is a non-empty array, call `ctx.ui.setStatus("xr-health", "xr: <n> friction alert(s) (xr health)")`. Ignore every failure.

### 3n. Stop backstop, once per outcome

`session_stop` fires on every main-turn settle; OMP resets its continuation flag whenever no hook continues (`#resetSessionStopContinuationState`, `session/agent-session.ts:6342` in 19.0.0), so `stop_hook_active` alone would nag about the same parked row on every later stop. Register `pi.on("session_stop", async (event, ctx) => ...)` with an in-memory `nudged: Set<string>` keyed by owner and never cleared on switch or branch:

1. Return nothing when `ctx.agent.kind !== "main"` or `event.stop_hook_active` is true.
2. List the owned sessions (`owned(...)`). On any error, return nothing.
3. A row is actionable when `row.owner === owner`, `row.pendingTransfer` is null or undefined, `watchers` has no entry for its base key `${owner}:${row.id}:${row.turn}`, and either `row.attention !== null`, or `row.state === "done"`, `row.kind` is `"plan"` or `"review"`, and `row.verdict === "REVISE"`.
4. Its outcome key is `${owner}:${row.id}:${row.turn}:${row.state}:${row.verdict}:${row.attention}`. Drop rows whose key is in `nudged`.
5. With no rows left, return nothing. Otherwise add their keys to `nudged` and return:

```ts
{ continue: true, additionalContext: "xr sessions owned by this session still need action:\n" + lines + "\nContinue the xr loop per the xr-omp skill. If a step needs the user's decision, say which and stop." }
```

where `lines` has one line per row: `<id> <kind> <state>[ verdict=<v>][ attention=<a>] next: <next ?? "xr result <id>">`.

Each outcome is raised at most once per OMP process, including across switching to another session and back. A row the user chose to park is not raised again until it changes (a new turn, state, verdict or attention).

### Step 3 tests

Extend `extensions/omp/xr-bridge.test.ts`. The `harness` stub (lines 5-24) records `registerTool` and `exec`. Extend it to capture `on(name, fn)` handlers and `sendMessage` calls, give `ctx.ui` a `confirm` stub returning a configurable value, make `ctx.sessionManager.getSessionId` return a settable value, and let `exec` answer from a function of (command, args) so a test can script `xr list`, `xr profiles --json`, the launch and each `xr wait`, including waits that resolve later (deferred promises). Tests, each of which fails on a plausible bug:

- `parseXrArgs`: `["ask", "--title", "--detach", "r1", "m"]` gives title `--detach` and positionals `r1`, `m`; a trailing `--title` throws; `--detach` and `--json` are switches.
- `settledText` names the meaning for 3, 10 and 13, says "unknown" for an unmapped code, and truncates long output with the `xr result <id>` hint.
- Receipt watch: `xr_run start --profile p b.md` whose launch returns a receipt `{id:"r1", turn:1, state:"done"}`, with `xr list` returning that row as `done` and owned: exactly one `xr wait r1:1 --for attention` exec and exactly one `sendMessage`.
- Stall then end: the attention wait exits 13, then the `--for end` wait for the same `r1:1` exits 0: two `sendMessage` calls, the second for exit 0.
- Stall, killed end wait, refresh: the attention wait exits 13; the end wait resolves with `killed: true` (no message, `notify` called); a `refresh` (trigger `agent_end`) starts a new `--for end` wait, which exits 0 and sends one message.
- Restart while stalled: a fresh bridge whose `xr list` returns `{state: "stalled", turn: 1}` starts `xr wait r1:1 --for attention`, which exits 13: one stall `sendMessage`, then an `xr wait r1:1 --for end` exec.
- One waiter per turn: with a deferred attention wait pending for `r1:1`, a `refresh` whose `xr list` reports `r1` as `stalled` starts no second wait; the attention wait then exits 0 and exactly one `sendMessage` is sent.
- Ownership lookup failure, then a newer turn: the wait for `r1:1` exits 0, the next `xr list` throws (no message, `notify` called); a later `refresh` whose `xr list` returns `r1` owned at turn 2 (`running`) re-arms `xr wait r1:1` (turn 1, not 2) and also starts `xr wait r1:2`; the `r1:1` wait exits 0 and exactly one `sendMessage` for `r1:1` is sent overall.
- Wait command failure: the wait for `r1:1` exits 70 (no message, one `notify`); it is not re-armed until the next `refresh`; a second 70 after that refresh adds no second `notify`; a third `refresh` re-arms it, the wait exits 0, and exactly one `sendMessage` is sent overall.
- Refresh racing a launch: a `refresh` starts with an empty `armed` and its `xr list` is deferred; meanwhile `xr_run start` returns receipt `r1:1` and the first `xr wait r1:1` exits 70; the deferred list then resolves empty: `r1:1` is not added to `delivered`. A later `refresh` whose list returns `r1` owned and `done` re-arms `xr wait r1:1`, which exits 0, and exactly one `sendMessage` is sent.
- Session switch during the ownership lookup: the wait for `r1:1` exits 0; while the ownership `xr list` is deferred, the active session id changes from `A` to `B` (watchers aborted) and back to `A`, and a `refresh` installs a replacement wait for `r1:1` before the deferred list resolves; the deferred list then resolves (and, in a second variant, rejects): the old handler sends nothing and leaves the replacement in `watchers`; the replacement's wait exits 0 and exactly one `sendMessage` is sent overall.
- Transfer while waiting: a deferred wait for `r1:1` resolves with exit 0 after `xr list` starts returning `r1` with `pendingTransfer` (or another owner): no `sendMessage`, and a later `refresh` starts no new wait for `r1:1`.
- Detach normalization: `ask r1 msg` (sessionId `r1`) execs argv with `--detach` and `--json` right after `ask`, once each; `cancel r1` execs without them; `start --detach b.md` gets `--json` and no second `--detach`. `start --profile p b.md --title` throws; the only exec it causes is one `xr friction add --kind guard-denial` (no `xr start`, no `xr list`, no `xr wait`).
- Target check: `sessionId: "r1"` with `args: ["cancel", "r2"]` throws and execs no `xr cancel`, with `r2` unowned; `args: ["ask", "r1"]` with `sessionId: "r1"` throws (one positional is the message) while the latest session in `xr list` is an unowned `r9`; `recover --resume r2` with `sessionId: "r1"` throws; bare `recover` throws.
- Repeated flags: `impl --profile a --profile=b b.md` throws; `impl --title "run build" --title "fix x" ...` throws.
- Profile guard: `start --model codex:x --thinking low b.md` throws when `confirm` returns false, runs xr when it returns true, and with `hasUI: false` throws without calling `confirm`.
- Haiku: `impl --profile impl-haiku --title "fix parser" b.md` throws when the profile's model is `claude:haiku`; `--title "run build"` passes; a non-haiku profile with `--title "fix parser"` passes; a failing `xr profiles --json` throws; `ask h1 "fix it"` throws when row `h1` has model `haiku`; `reply h1 Q1=x` passes.
- Bash guard: blocks `xr ask r1 hi`, `cd /x && XR_OWNER=a xr impl b.md`, `timeout 5m xr reply r1 Q1=x`, `xr recover --resume r1` with the xr_run reason; blocks `xr committee ...` and bare `xr recover` with the "not available" reason; allows `xr list --json`, `xr status r1`, `xr wait r1:1`, `echo "xr ask r1"`, `rg xr README.md`.
- Friction: an `xr_run` call whose xr exit is 2 triggers an `xr friction add --kind cli-usage` exec whose argv contains `XR_OWNER=<owner>`.
- Stop backstop: a row `{state: "done", kind: "review", verdict: "REVISE", turn: 2}` gives `continue: true` with the id in `additionalContext`; a second stop with the same row gives nothing; after switching to another session id and back (trigger `session_switch` twice), the same row still gives nothing; the same session at turn 3 with `verdict: "REVISE"` gives `continue: true`; `{state: "running"}`, `{state: "done", verdict: "AGREE"}`, a row with `pendingTransfer`, and `stop_hook_active: true` give nothing.
- Result line: with `hasUI: true` the launch result mentions the xr-settled message; with `hasUI: false` it contains `timeout: 0` and no `xr wait` exec is started.
- `xr_run` refuses `wait`.

Acceptance:

1. From the repo root, `bunx tsc --noEmit` and `bun test extensions/omp/xr-bridge.test.ts` pass.
2. Live smoke check, after step 2's profiles exist, in a fresh interactive OMP session (reload so the bridge loads): create a scratch repo (`d=$(mktemp -d) && git -C "$d" init && echo 'x = 1' > "$d/a.py" && git -C "$d" add a.py && git -C "$d" commit -m init`), write a brief file `$d.brief.md` containing "Review the last commit (git show HEAD).", then call `xr_run` with `args: ["start", "--profile", "review-opus", "--project", "<abs $d>", "--ide", "off", "--title", "bridge smoke", "<abs $d.brief.md>"]`. Observe: the tool result is a receipt with the watcher line, and within a few minutes an `xr-settled` message appears and starts a turn. The claude harness has one slot; run this when no other claude xr turn is running.

## Step 4: skills

### 4a. `dotfiles/home_dir/.agents/skills/xr/SKILL.md` (shared by Claude Code and OMP)

- Turn protocol table: row `3 / 4` reads "plan or review REVISE / BLOCKED" and points at Plan review and Code review.
- Model selection (`SKILL.md:36-44`): standing defaults become code review `review-opus`; plan review `plan-review-6.2`, or `plan-review-6.2-high` when the plan changes a persisted format, a protocol between components, a production deploy or a data migration, decided at launch and again at each revision (a revision that adds such a change sends the next `xr ask` with `--profile plan-review-6.2-high`; the same model keeps the session); implementer `impl-6.2`. Other implementers by profile: `impl-sonnet`, `impl-terra`, `impl-luna`, `impl-haiku` (mechanical work only; no follow-up asks). `impl-luna-build` is the build-only lane. Reverse planning: `plan-author-6.2` writes, `review-opus` reviews.
- Labels (code review step 5, `SKILL.md:57`, and plan review step 4, `:71`): label only findings of a reviewer whose base model differs from yours; `xr label` refuses a source with the reviewer's base model (`cli/Commands.java:459`, `Calibration.checkNotSelf`). An Opus orchestrator labels astra plan-review findings (`--source omp:anthropic/claude-opus-5-5` from OMP, `claude:opus` from Claude Code) but records only dispositions for `review-opus` findings in code review and reverse plan review. Never invent another source identity to get past the check.
- Code review steps 5 and 6: a review now exits 3 on REVISE; every follow-up while findings are open carries `## Dispositions`; challenging a finding is `F<n>: rejected - <counter-evidence>` with any discussion above the heading.
- Impl step 6 (`SKILL.md:97`): reorder to gate, then code review by `review-opus` until AGREE, then commit. Today it says commit, then review.
- Plan review step 1: refer to Model selection; name no profile there.

### 4b. `local-ai-tools/skills/xr-omp/SKILL.md`

Keep the existing ownership rules. State that this skill takes precedence over the shared xr skill in OMP where they differ. Add:

- Waiting: launch through `xr_run` (it adds `--detach --json`). In an interactive main session, including plan mode, do not wait: the bridge posts an `xr-settled` message with the exit code and `next` (in plan mode it arrives with the next turn). When the `xr_run` result says there is no watcher (subagent or headless session), run `xr wait <id>:<turn>` through bash with `async: true` and `timeout: 0`; on exit 13, run `xr status <id>`, then `xr wait <id>:<turn> --for end` the same way.
- Plan loop (D1): write the plan; pick `plan-review-6.2` or `plan-review-6.2-high` by the effort rule; `xr_run plan --profile <p> --plan <abs> --project <abs> <brief>`. On exit 3: verify each finding in code, revise the plan, label the findings, write a file whose `## Dispositions` section has one line per open finding, `xr_run ask <id> @<file>` with `sessionId: <id>` (re-apply the effort rule; raise to `plan-review-6.2-high` with `--profile` when the revision adds a high-effort change). Repeat until exit 0 (report) or 4 (report the blocker). Exit 10: answer with `xr_run reply` unless the question needs the user.
- Reverse plan mode (D1): `xr_run impl --profile plan-author-6.2` with a brief naming the plan file to write and saying it edits nothing else; when done, `xr_run plan --profile review-opus --plan <that file>`. On REVISE: verify findings, send the accepted ones to the author with `xr_run ask <author-id>`, wait for its settle, then send dispositions to the reviewer. Record dispositions; do not label (same base model).
- Implementation loop (D2, D3): `xr_run impl --profile <impl profile>`; when done, gate it (full diff against the brief, build in a throwaway subagent). Gate failure: `xr_run ask <impl-id>` with the gate result, except for a haiku session, where the fix goes to a new impl session with another profile, briefed from `xr template handoff`. Gate green: `xr_run start --profile review-opus` on the pending diff for round 1, `xr_run ask <review-id>` with dispositions for later rounds. On exit 3: verify findings, record dispositions (no labels: same base model), send the accepted ones to the implementer (same haiku exception), gate again, then the next review round. Exit 0: commit per repo rules. Exit 4: report.
- Stop rule: a finding the reviewer raises again after two evidence-backed rejections goes to the user. Otherwise keep iterating without asking.
- Not available to the agent: `xr committee`, `xr transfer`, bare `xr recover`; ask the user. Find lost turns with `xr list --json --owner <session id>` and continue them with `xr_run recover --finish <id>` or `--resume <id>`.

Acceptance for step 4, by walking two examples through the edited text and checking each step has one unambiguous instruction:
- A failed gate on an `impl-sonnet` session, then a REVISE from `review-opus`, then AGREE: gate result goes back by `ask`, review round 2 carries dispositions, no labels are recorded, commit happens after AGREE.
- A plan that changes a protocol between components: reviewed with `plan-review-6.2-high` from round 1; REVISE leads to a revised plan, labels with the orchestrator's source, and dispositions.

## Risks

- Mandatory review dispositions (1c) change behaviour for the Claude Code orchestrator too: its free-form "do you stand by F3?" follow-ups now need disposition lines. Step 4a covers the skill; the Claude Code xr-bridge mod does not parse review asks.
- A review turn exiting 3 can surprise a script that treats a non-zero `xr wait` as failure. Known callers: the xr skill (updated in 4a) and the chunky-boi lane scripts the skill names (`testing/lanes/*.sh`), which run impl sessions, not reviews. `[INFERENCE]`: check those scripts before merging step 1.
- `deliverAs: "aside"` starts a turn when idle; several settles in a row start several turns. `delivered` prevents duplicates per turn, not bursts.
- `claude` has one slot (no `claude=` in `~/.config/xr/slots.properties`). `review-opus`, `impl-sonnet` and `impl-haiku` share it, so a claude implementer and the Opus reviewer cannot run at once. The loop alternates them, so this limits throughput but cannot deadlock.
- `armed`, `delivered`, `stallDelivered`, `warned` and `nudged` are in memory: after an OMP restart, the backstop can raise each parked outcome once more, and `refresh` re-arms waits only for turns still running or stalled. A turn whose result was not delivered before the restart and that has ended since is reported only through the stop backstop and `/xrstatus`.
