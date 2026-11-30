# xr: fixes from the 2026-11-30 usage audit

Status: accepted by the user on 2026-11-30; implemented on branch `xr-usage-fixes`.

## Goal

Make the next audit a query instead of transcript mining, remove xr surface that nobody calls, stop the failed calls that recur most, and decide how the gemini-4 models in agy are used through xr.

Each task below names its evidence and what is lost without it. A task that cannot name a loss is in "Not doing".

## Evidence

- Claude Code audit: 2004 xr Bash calls from 68 Claude Code sessions, 2026-10-24 to 2026-11-30; 171 failed (8.5%). Report and scripts: the session scratchpad `xr-usage-audit.md`.
- omp audit: 161 model-issued xr bash calls in 18 omp sessions plus 22 `xr_run` calls; no omp work session used xr after 2026-11-19, and omp prompts say "no xr" (`rg -l -i '\bno xr\b' ~/.omp/agent/sessions` matches 66 files). Report: the session scratchpad `xr-usage-audit-omp.md`.
- `xr health --days 30` on 2026-11-30: 182 friction events, 132 of them `usage-error`; the top fingerprint is `usage-error-c19a9b1d` ("--help: unknown command", 29 events).
- gemini-4 replay evaluation (2026-11-30): see task 6; outputs and the judgement in the session scratchpad `agy-eval/`.

## Tasks

### 1. Help that works

Evidence: 56 help lookups in 29 Claude Code sessions and 4 in omp. `xr --help` and `xr help` fall to the `default` branch of `Xr.main` (`src/main/java/xr/Xr.java:72`) and record `usage-error` friction; `xr plan --help` fails in `Flags.parse` with "flag --help needs a value" (`src/main/java/xr/cli/Flags.java:44`). The omp bridge rejects `--help` too (omp audit). These are the top three usage-error fingerprints (`c19a9b1d`, `7ea91ba0`, `89adf44d`, 40 events in 30 days).

Lost without it: every session that looks up a flag spends a failed call, and the help fingerprints keep the friction alert list full of noise (task 3).

Change: `xr help`, `xr --help`, `xr -h` print the full usage and exit 0. `xr help <verb>`, `xr <verb> --help`, `xr <verb> -h` print that verb's lines of the usage text (the `xr <verb>` line and its indented continuation lines) and exit 0. None of these records friction. An unknown verb after `help` is a usage error as today. In `extensions/omp/xr-bridge.ts`, let `--help`/`-h` through on every verb the bridge already accepts.

Acceptance: tests in `src/test/java/xr/cli/` for each form, asserting exit 0, the expected first line and that `friction.jsonl` gains no line; a bridge test for `xr_run plan --help`. After it lands: `xr friction resolve` for the three fingerprints with the commit.

### 2. Invocation log

Evidence: the audit could not recover exit codes for 144 background calls in Claude Code and 9 in omp, could not count the calls the omp bridge makes itself, and derived wait durations, retries, help lookups and polling from transcript timestamps. `reviews.jsonl` records turns, not CLI calls; `orchestrator` is set only from `CLAUDE_CODE_SESSION_ID` on `launch` events (`src/main/java/xr/session/Launcher.java:52`), so omp-issued sessions carry no caller.

Lost without it: the next audit repeats this session's transcript mining, and the effect of tasks 1, 4 and 5 cannot be measured.

Change: every xr CLI call except `run-turn` appends one line to `${XDG_STATE_HOME:-~/.local/state}/xr/invocations.jsonl`: `ts`, `verb`, `flags` (flag names only, never values), `positional` (count), `targets` (the `<id>:<turn>` pairs the command resolved, a list, because `xr wait` takes several; the created id for a launch; empty when the verb has none), `exit`, `ms`, `orchestrator` (`CLAUDE_CODE_SESSION_ID` when set), `owner` (`XR_OWNER` when set), `caller` (`XR_CALLER` when set, else absent). No brief text, message text, paths or flag values. `Xr.main` computes one exit code and calls `System.exit` once, so the line is written for every outcome that reaches it, including usage errors and internal errors. A JVM shutdown hook writes the line with `exit: "terminated"` when the process ends by SIGTERM or SIGINT first, which covers the bridge aborting a wait (`extensions/omp/xr-bridge.ts:372`); a SIGKILL leaves no line, and that limit is stated in the README. A write failure is ignored, never fatal. A separate file keeps `reviews.jsonl`, which xr replays for state, unchanged.

In `extensions/omp/xr-bridge.ts`, the bridge's own calls (`xr list` at `:276`, `xr profiles` at `:321`, its health poll until task 3 removes it, and its waits) set `XR_CALLER=omp-bridge` and the current `XR_OWNER`; `xr_run` calls set `XR_CALLER=omp-xr_run`. Without this the log cannot separate the bridge's polling from the agent's calls, which the omp audit could not count.

Acceptance: tests for a success, a usage error, an internal error, a `wait` on two targets (its `ms` covers the wait, `targets` holds both resolved pairs) and a `wait` on a bare id (resolved to its latest turn); a subprocess test that sends SIGTERM to a running `xr wait` and finds a `terminated` line; a test that no flag value or positional text reaches the file; a bridge test that its `xr list` exec carries `XR_CALLER=omp-bridge` and `XR_OWNER`.

### 3. Remove the omp friction band and `/xrhealth`

Evidence: `/xrhealth` (added 2026-11-25, `6bebf4f`) was run 6 times, all `dismiss`, never `show`; three within about 10 s of session start (omp audit). omp work sessions stopped using xr after 2026-11-19, so the band reaches sessions that never call xr. The Claude Code band mod no longer exists, so omp is the only place the band shows.

Lost without it: the band and its command stay as code and tests that exist only to be dismissed. Lost with it: no passive friction notice anywhere; friction stays visible through `xr health` and `/xr-improve`, which is how it was fixed so far.

Change: delete the `xr-health` status entry, its `xr health --json` poll, the `xr-health-dismissed` entry handling and the `/xrhealth` command from `extensions/omp/xr-bridge.ts`, their tests in `extensions/omp/xr-bridge.test.ts`, and the `/xrhealth` paragraph of the repository `README.md`. `xr health` and `xr friction` stay.

Acceptance: `bun test extensions/omp/xr-bridge.test.ts` passes; `rg -n 'xrhealth|xr-health' extensions README.md` finds nothing.

### 4. Delete unused verbs and flags

Evidence: zero calls from Claude Code and omp in the audit window for `xr committee`, `xr verdict-check` and `xr wait --stall`. Nothing calls them at run time; they are referenced by tests, documentation, skill text, profile notes, peer-guard and the bridge's verb lists.

Lost without it: help text and code paths that every reader of `xr --help` and every change to the session code still carries.

Change:
- `committee`: `src/main/java/xr/cli/Committee.java`, its `Xr.java` case and usage lines, the committee-only rebuttal path in `Commands.java` (`record Rebuttal` at `:277` and the dispositions bypass at `:324`), its tests, its section of `tools/xr/README.md` (`:21` and the section it opens), the committee paragraph of the `xr` skill (dotfiles `home_dir/.agents/skills/xr/SKILL.md:119`), the `xr-omp` skill line, the bridge refusal at `xr-bridge.ts:241`, and the committee wording in the `opus` profile's notes (dotfiles `home_dir/.config/xr/profiles.json:156`).
- `verdict-check`: its case and usage line, its CLI tests (the verdict parser and its tests stay, since every plan turn uses them), `tools/xr/README.md:190`, the bridge allow-list entries at `xr-bridge.ts:24` and `:546`, and peer-guard's xr sub-command list at `~/.claude/mods/peer-guard/hooks/rules.ts:367`.
- `wait --stall`: the flag and its usage text; the default stall window `Waiter.STALL` and its tests stay.

Acceptance: `xr committee`, `xr verdict-check` and `xr wait x --stall 1m` exit 2; the touched xr test classes, `bun test extensions/omp/xr-bridge.test.ts` and the peer-guard tests pass; `rg -n 'committee|verdict-check|--stall'` over `tools/xr`, `extensions`, `skills`, the dotfiles skill and profiles, and peer-guard finds only history (`docs/plans/`, git log).

### 5. Profiles for the models launched raw

Evidence: 42 peer-guard denials of xr launches with a raw `--model` in Claude Code (recount from the audit's call table); since 2026-11-19 nearly all name `omp:openai-codex/gpt-6-astra` (review and plan, medium and high) or `omp:openai-codex/gpt-6.1-terra` (impl, high), which have no profile. A launch with `--profile` passes peer-guard (`~/.claude/mods/peer-guard/hooks/rules.ts:375`).

Lost without it: one denial and one question round trip in each session that uses those models.

Change (proposed entries, the user approves names and settings before they are added): in dotfiles `home_dir/.config/xr/profiles.json`, `review-astra` (`omp:openai-codex/gpt-6-astra`, medium, kinds review and plan), `review-astra-high` (same model, high, review and plan) and `impl-terra-omp` (`omp:openai-codex/gpt-6.1-terra`, high, impl). No code change.

Acceptance: `xr profiles` lists them; `review-astra` and `review-astra-high` pass validation on `xr start` and `xr plan`, and `impl-terra-omp` on `xr impl`.

### 6. gemini-4 in xr: chores only, no review harness

Evidence: a replay of 4 past code reviews (xr sessions `20261118-020501`, `20261117-204100`, `20261127-185000`, `20261124-135354`, reviewed state pinned by commit) on agy with the original brief and nudge, scored by a separate judge against the original reviewer's labelled turn-1 findings, with every extra finding checked in the code:

| Model | Runs | Accepted findings found | Extras valid / dubious / invalid | Median time | Median tokens |
|---|---|---|---|---|---|
| gemini-4-hydrogen-high | 3 | 14.5 of 32 (45%) | 8 / 7 / 0 | 445 s | 367k |
| gemini-4-neon-medium | 4 | 13.5 of 48 (28%) | 9 / 5 / 0 | 356 s | 218k |
| gemini-4-hydrogen-medium | 3 | 6.5 of 32 (20%) | 3 / 2 / 0 | 174 s | 140k |
| gemini-4-carbon-medium | 1 | 1 of 5 (20%) | 3 / 0 / 0 | 1259 s | 424k |

For scale: on the same tree (`b8e5d86`), the opus review and the gpt-6.2-astra review (`20261127-183458`) share about 6 accepted findings out of 16 and 9, so recall against one reviewer's labels understates any second reviewer. No gemini extra was invalid, and five valid defects were ones the original reviewers missed. hydrogen-medium called one change "clean" where the original had 11 accepted findings.

Limits of the scoring: "found" counts a full match as 1 and a partial match as 0.5; the samples are unequal (carbon-medium 1 run, only neon-medium ran the fourth case, where it scored 0.5 of 16); the valid and dubious calls are one judge's.

All 40 planned runs (10 cases, 4 models) were attempted; 11 succeeded. After those, the remaining runs failed with agy's "Individual quota reached ... Resets in 3h51m" (one carbon-medium run hit it after 26 minutes and 595k tokens), and one carbon run failed with "backend returned an empty conversation id". The four plan-review cases got no successful run. Successful turns took 3 to 21 minutes (median 174 s to 1259 s per model) against a median of 1 to 2 minutes for the codex, omp and claude reviewers in the Claude Code audit.

Decision (proposed): agy stays chore-only in xr, on gemini-4-hydrogen-high (the user's uncommitted default change); no agy session harness for review or plan, no neon or carbon profiles. Lost by not building it: a third model family as a reviewer, with complementary findings. The quota evidence is one mixed-model batch, not a measured capacity: about a dozen long review runs were enough to exhaust the quota that chores share. The decision is revisited if the quota or turn times change.

Change: none beyond committing the user's chore default change, which is theirs to commit.

## Order

1, 2, then 4, 3, 5. Task 6 changes no code. Task 2 lands before the deletions so their effect is measurable; tasks 1 and 4 touch the same usage text and go in that order.

## Not doing

- Token and cost per turn: no stated goal needs it; the audit questions were answered without it.
- A finding-to-fix-commit link and recording verdict overrides: no current question depends on them.
- peer-guard logging its own denials to `friction.jsonl`: the invocation log does not see hook denials, but the audit counted them from transcripts, and task 5 removes most of them.
- Richer dispositions errors: the ask refusals already list the open finding ids and the line format (`friction.jsonl`: "needs a \"## Dispositions\" section with one line per open finding: F1, F2, ...", "F1 is not an open finding (open: F3, F6)", "a disposition line reads `<id>: accepted|rejected|superseded - <reason>`; got: ..."); about 10 ask refusals in 30 days, and the remaining cause is text placed under the heading, which a better message would not prevent.
- An `xr audit` export: `invocations.jsonl` and `reviews.jsonl` are flat enough for `jq`.
- A dev-session flag: derivable at query time from the project path.
- From Orca and herdr: liveness separate from outcome, `xr explain`, `xr impl --worktree new`, `xr seen`, `xr search`, a hook directory. None answers a failure the audit found; the 10 lost turns show no case of a live turn recorded as lost.
- Merging `xr models` and `xr profiles`: 131 lookups, none failing; the skill already says to start from `xr profiles`.
- Skill guidance on reusing a reviewer across rounds: three complaints, cause not verified, and the skill already says follow-ups go through `xr ask`.
- Deleting `transfer`, `facade`, `--idem`, `record`, `recover`: open questions for the user, outside this plan.

## Verification

Each task's tests, run with `./mvnw test -Dtest=<classes>` for xr and `bun test extensions/omp/xr-bridge.test.ts` for the bridge. The uncommitted chore default change in `SessionArgs.java`, `Commands.java` and `SessionArgsTest.java` (gemini-3.8-flash-medium to gemini-4-hydrogen-high) is the user's and is not part of this plan.
