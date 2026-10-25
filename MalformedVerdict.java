package xr;

final class MalformedVerdict extends RuntimeException {
    MalformedVerdict(String why) {
        super(why);
    }
}
