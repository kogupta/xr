package xr;

import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;

/// One line of a `## Dispositions` section: `<id>: <accepted|rejected|superseded> - <reason>`.
record Disposition(String id, Resolution resolution, String reason) {
    enum Resolution {
        ACCEPTED, REJECTED, SUPERSEDED;

        String key() {
            return name().toLowerCase(Locale.ROOT);
        }

        static Optional<Resolution> of(String key) {
            return Arrays.stream(values()).filter(r -> r.key().equals(key)).findFirst();
        }
    }
}
