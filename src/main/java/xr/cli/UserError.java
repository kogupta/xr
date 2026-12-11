package xr.cli;

/// A usage error or a refusal: xr prints the message and exits 2.
public final class UserError extends RuntimeException {
    @java.io.Serial
    private static final long serialVersionUID = 1L;

    public UserError(String message) {
        super(message);
    }
}
