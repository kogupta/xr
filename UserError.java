package xr;

// ---------------------------------------------------------------- helpers

final class UserError extends RuntimeException {
    UserError(String message) {
        super(message);
    }
}
