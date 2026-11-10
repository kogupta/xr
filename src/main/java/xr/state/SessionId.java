package xr.state;

/// The harness's own id of a conversation (omp session, codex thread, claude session, agy conversation), known once the first turn ends; `xr ask` resumes it.
public record SessionId(String value) {
    public SessionId {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("empty session id");
    }

    @Override
    public String toString() {
        return value;
    }
}
