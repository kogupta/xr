package xr;

// ---------------------------------------------------------------- review state

/// `--ide auto|require|strict|off`: whether a turn gets IDE tools (see [Xr#nav]). Stored per session in lowercase.
enum Ide {
    AUTO, REQUIRE, STRICT, OFF;

    static Ide parse(String value) {
        return switch (value) {
            case "auto" -> AUTO;
            case "require" -> REQUIRE;
            case "strict" -> STRICT;
            case "off" -> OFF;
            default -> throw new UserError("unknown --ide '" + value + "'; valid: auto, require, strict, off");
        };
    }

    String key() {
        return name().toLowerCase();
    }

    /// The tools one turn gets. IDE_ONLY is IDE plus no built-in search: omp runs without bash, grep and glob, claude without Grep and Glob.
    enum Nav {
        NONE, IDE, IDE_ONLY;

        boolean ide() {
            return this != NONE;
        }
    }
}
