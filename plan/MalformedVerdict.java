package xr.plan;

public final class MalformedVerdict extends RuntimeException {
    @java.io.Serial
    private static final long serialVersionUID = 1L;

    MalformedVerdict(String why) {
        super(why);
    }
}
