package xr.state;

/// A turn number: the first turn of a session is 1.
public record TurnNo(int value) implements Comparable<TurnNo> {
    public static final TurnNo FIRST = new TurnNo(1);

    public TurnNo {
        if (value < 1) throw new IllegalArgumentException("turn numbers start at 1, got " + value);
    }

    public boolean isFirst() {
        return value == 1;
    }

    public TurnNo next() {
        return new TurnNo(value + 1);
    }

    public int compareTo(TurnNo o) {
        return Integer.compare(value, o.value);
    }

    @Override
    public String toString() {
        return String.valueOf(value);
    }
}
