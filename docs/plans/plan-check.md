# Plan checker for xr

## Goal

`xr plan` refuses a plan whose tasks are not tied to the plan's acceptance checks, and `xr plan-check` shows the plan's tasks as a DAG with its critical path and the tasks that can run in parallel.

## Checks

- C1: `./mvnw clean verify` in `tools/xr` passes, with a test for every refusal rule and for the schedule of a known DAG.
- C2: `xr plan-check docs/plans/plan-check.md` exits 0 and prints this plan's waves, critical path, makespan and total cost.
- C3: `xr plan --plan <file>` with a task that unblocks no check exits 2 before any model turn, naming the task.
- C4: the global CLAUDE.md "Plans" section and the xr skill describe the plan format and `xr plan-check`.

## Budget

10h

## Tasks

| Task | Cost | After | Unblocks | Work |
| --- | --- | --- | --- | --- |
| T1 | 3h | - | C1 | Parse plan markdown into records (goal, checks, budget, tasks, not doing) and report every structural error |
| T2 | 2h | T1 | C1, C2 | Schedule: cycle detection, critical path method (earliest start, earliest finish, slack, critical path, makespan), parallel waves |
| T3 | 1.5h | T2 | C2 | Render the text report and a mermaid graph; `--write` replaces the plan's `## Schedule` section |
| T4 | 1h | T3 | C2 | `xr plan-check <file> [--write]` command, help text and README |
| T5 | 1h | T1 | C3 | Refuse `xr plan` launches and `xr ask` rounds of plan sessions whose plan fails the check |
| T6 | 0.5h | T4 | C4 | Document the format in CLAUDE.md and the xr skill (orchestrator, not the implementer) |

## Not doing

- Judging whether a task really serves the goal: the plan reviewer's side-quest finding covers it.
- Scheduling with a limited number of workers: waves assume as many workers as needed, as in the critical path method.
- Cost units other than `m`, `h` and `d` (8h).
- Migrating existing files under `docs/plans/`; they are history.
- A flag that skips the check at launch.
