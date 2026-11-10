package xr.plan;

import java.util.regex.Pattern;

/// The id a reviewer gives a finding (`F1`). It must fit a disposition line (`F1: accepted - ...`) and a label argument (`F1=accept:verified`), so it has no whitespace, `:` or `=`.
public record FindingId(String value) {
    static final Pattern SHAPE = Pattern.compile("[^\\s:=]+");

    public FindingId {
        if (value == null || !SHAPE.matcher(value).matches()) {
            throw new IllegalArgumentException("a finding id is non-empty and has no whitespace, ':' or '=': '" + value + "'");
        }
    }

    @Override
    public String toString() {
        return value;
    }
}
