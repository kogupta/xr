package xr.state;

import java.util.regex.Pattern;

/// The id of a session: the name of its run directory (`20261105-032116`, with a `-2` suffix for a second run in the same second). Letters, digits, `.`, `_` and `-` only, so it is safe in a path and in a shell command.
public record ReviewId(String value) {
    static final Pattern SHAPE = Pattern.compile("[A-Za-z0-9._-]+");

    public ReviewId {
        if (value == null || !SHAPE.matcher(value).matches()) throw new IllegalArgumentException("bad review id '" + value + "'");
    }

    public static ReviewId of(String value) {
        return new ReviewId(value);
    }

    @Override
    public String toString() {
        return value;
    }
}
