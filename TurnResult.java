package xr;

import java.util.List;
import java.util.Optional;

/// `structured` is the claude result event's structured_output object, when the turn has one.
record TurnResult(Optional<String> sessionId, String finalText, List<String> toolCalls, Optional<Json> structured) {
    TurnResult(Optional<String> sessionId, String finalText, List<String> toolCalls) {
        this(sessionId, finalText, toolCalls, Optional.empty());
    }
}
