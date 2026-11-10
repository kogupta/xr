package xr.cli;

import xr.friction.FrictionKind;

import java.util.Optional;

// ---------------------------------------------------------------- helpers

/// A usage error or a refusal: xr prints the message and exits 2. `friction` is what [xr.Xr#main] records it as (a usage error unless the refusal is a breaker trip or a refused reply), `session` the xr session it concerns when known.
public final class UserError extends RuntimeException {
    @java.io.Serial
    private static final long serialVersionUID = 1L;

    private final FrictionKind friction;
    private final String session;

    public UserError(String message) {
        this(message, FrictionKind.USAGE_ERROR, null);
    }

    public UserError(String message, FrictionKind friction, String session) {
        super(message);
        this.friction = friction;
        this.session = session;
    }

    public FrictionKind friction() {
        return friction;
    }

    public Optional<String> session() {
        return Optional.ofNullable(session);
    }

    /// The same refusal recorded as `kind` for `session`; a refusal that is already more than a usage error keeps its kind and session.
    public UserError as(FrictionKind kind, String session) {
        var e = new UserError(getMessage(), friction == FrictionKind.USAGE_ERROR ? kind : friction, this.session != null ? this.session : session);
        e.setStackTrace(getStackTrace());
        return e;
    }
}
