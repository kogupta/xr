package xr;

// ---------------------------------------------------------------- review state

/// `--ide auto|require|off`: whether a turn gets IDE tools (see [#ideOn]). Stored per session in lowercase.
enum Ide {
    AUTO, REQUIRE, OFF;

    static Ide parse(String value) {
        return switch (value) {
            case "auto" -> AUTO;
            case "require" -> REQUIRE;
            case "off" -> OFF;
            default -> throw new UserError("unknown --ide '" + value + "'; valid: auto, require, off");
        };
    }

    String key() {
        return name().toLowerCase();
    }
}
