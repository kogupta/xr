package xr.plan;

import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;

public record Finding(String id, Severity severity, String claim, String evidence, String requiredChange) {
    /// The `severity` values of plan-verdict.schema.json.
    public enum Severity {
        BLOCKING, MAJOR, MINOR;

        public String key() {
            return name().toLowerCase(Locale.ROOT);
        }

        static Optional<Severity> of(String key) {
            return Arrays.stream(values()).filter(s -> s.key().equals(key)).findFirst();
        }
    }
}
