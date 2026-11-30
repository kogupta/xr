# xr plan-check: review round 1 fixes

The reviewer found two parser defects; both are confirmed. Fix them in `PlanCheck.java` only; do not change `xr.markdown.Markdown`, which chore briefs also use.

- F1: plan sections are found with `Markdown.section`, which splits at every heading level. A `### Sub` heading inside `## Goal` cuts the goal short, a `### Goal` elsewhere (for example inside an old `## Schedule`) can be picked instead of `## Goal`, and a plan with only `###` headings passes. Required: split the plan at `## ` headings only (outside fences), keep deeper headings as text of their parent section, never read input from `## Schedule`, and add regression tests for each of the three cases.
- F2: `cells` splits a table row at every `|`, so a cell with an escaped pipe (`Handle A\|B`) adds a column and the row is rejected. Required: split only at unescaped pipes, unescape `\|` in the cell text, and test an escaped pipe in Work plus an extra ignored column.

Same constraints as `docs/briefs/plan-check.md`: no commits, no build (the orchestrator builds), minimal diff.
