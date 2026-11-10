package xr.session;

import xr.json.Json;

import java.util.List;
import java.util.Optional;

/// `structured` is the claude result event's structured_output object, when the turn has one. `parsedEvents` says the log held at least one event the harness parser could read, of any type: a non-zero exit after one is failed, before any is harness-failed (see [PostProcess]).
public record TurnResult(Optional<String> sessionId, String finalText, List<String> toolCalls, Optional<Json> structured, boolean parsedEvents) {
    /// A turn whose log held no readable event.
    public TurnResult(Optional<String> sessionId, String finalText, List<String> toolCalls) {
        this(sessionId, finalText, toolCalls, Optional.empty(), false);
    }

    public TurnResult(Optional<String> sessionId, String finalText, List<String> toolCalls, Optional<Json> structured) {
        this(sessionId, finalText, toolCalls, structured, false);
    }
}
