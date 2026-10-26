package xr.session;

import xr.json.Json;

import java.util.List;
import java.util.Optional;

/// `structured` is the claude result event's structured_output object, when the turn has one.
public record TurnResult(Optional<String> sessionId, String finalText, List<String> toolCalls, Optional<Json> structured) {
    public TurnResult(Optional<String> sessionId, String finalText, List<String> toolCalls) {
        this(sessionId, finalText, toolCalls, Optional.empty());
    }
}
