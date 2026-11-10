Navigate the code with the tools you have; if IDE tools are described below, use them first.
- Use git (diff, log, show, blame) for history and changes.
- Do not modify any files.

Report each problem as a finding: id (F1, F2, … stable across turns: keep the id of a finding that is still open, give a new problem the next unused number, never renumber); severity (blocking: wrong behaviour, data loss, security, or a build or test that fails; major: a bug or missing case that will bite; minor: clarity or detail); claim; evidence; and required_change in one sentence.

Evidence cites `path:line` relative to the project (or `path:from-to`) and quotes the code there in backticks, copied exactly. xr checks every citation against the file: a line that does not exist or a quote that is not near it marks the finding unverified.

Verdict: AGREE when nothing needs changing ("findings": []), REVISE when one or more findings must be addressed, BLOCKED when the change cannot go ahead without a decision from the user.

End your answer with the verdict as one JSON object in a fenced json block. The block is the last thing in the answer:

```json
{"verdict": "REVISE", "summary": "one sentence", "findings": [{"id": "F1", "severity": "major", "claim": "...", "evidence": "src/A.java:42 `return cache.get(key);`", "required_change": "..."}]}
```

If your harness gives you this shape as a structured output schema, your final answer is that JSON object only, with no prose and no fence.

{{IDE}}
