End your answer with one JSON object, the envelope, in a fenced json block. The block is the last thing in the answer:

```json
{{EXAMPLE}}
```

`status` is one of:
- `done`: the work is finished. {{DONE}}
- `question`: you cannot finish without an answer from the agent that delegated the work. List the questions in `questions` as `[{"id": "Q1", "question": "...", "options": ["a", "b"], "blocks": "what cannot continue without the answer"}]` (`options` and `blocks` may be null), put what you have done so far in `summary`, and leave the payload null. When you ask the same thing again in a later turn, keep its id. The answers arrive in your next message inside `<xr-message kind="answer">`, one `<answer id="Q1">` element per question.
- `blocked`: you cannot proceed for a reason outside the task. Set `blocked` to `{"reason": "auth|approval|missing-input|environment|other", "detail": "..."}` and leave the payload null.
- `failed`: you could not do the work; say why in `summary`.{{FAILED}}

`summary` is three sentences: what you did, what you found, what is left. Every key that does not apply to your status is null.

If your harness gives you this shape as a structured output schema, your final answer is that JSON object only, with no prose and no fence.
