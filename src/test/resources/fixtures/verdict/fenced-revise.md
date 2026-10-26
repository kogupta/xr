I checked the plan against the brief and the repository. Step 2 is missing a rollback, so the plan cannot be undone once step 3 runs.

```json
{"verdict": "REVISE", "summary": "Step 2 has no rollback.", "findings": [{"id": "F1", "severity": "major", "claim": "Step 3 cannot be undone once it runs.", "evidence": "PLAN.md steps 2 and 3", "required_change": "Add a rollback step after step 2."}]}
```
