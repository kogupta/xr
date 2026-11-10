package xr.envelope;

/// A final answer that is not a valid envelope for its turn: no JSON object, a status the matrix does not allow with its payload, or a payload that breaks its own rules.
public final class MalformedEnvelope extends RuntimeException {
    @java.io.Serial
    private static final long serialVersionUID = 1L;

    public MalformedEnvelope(String why) {
        super(why);
    }
}
