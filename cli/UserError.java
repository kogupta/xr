package xr.cli;

// ---------------------------------------------------------------- helpers

public final class UserError extends RuntimeException {
    @java.io.Serial
    private static final long serialVersionUID = 1L;

    public UserError(String message) {
        super(message);
    }
}
