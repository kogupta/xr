package xr.plan;

import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;

/// One line of a `## Dispositions` section: `<id>: <accepted|rejected|superseded> - <reason>`.
public record Disposition(String id, Resolution resolution, String reason) {
    public enum Resolution {
        ACCEPTED, REJECTED, SUPERSEDED;

        public String key() {
            return name().toLowerCase(Locale.ROOT);
        }

        public static Optional<Resolution> of(String key) {
            return Arrays.stream(values()).filter(r -> r.key().equals(key)).findFirst();
        }
    }
}
