package xr;

// ---------------------------------------------------------------- helpers

final class UserError extends RuntimeException {
    @java.io.Serial
    private static final long serialVersionUID = 1L;

    UserError(String message) {
        super(message);
    }
}
