The plan needs a decision about the data retention period before any step can be written.

```json
{"verdict": "BLOCKED", "summary": "The retention period is not decided.", "findings": [{"id": "F1", "severity": "blocking", "claim": "The plan deletes rows older than a period it never states.", "evidence": "PLAN.md step 4 says old rows are removed", "required_change": "State the retention period, or ask the owner for it."}]}
```
