package xr.plan;

import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/// One line of a `## Dispositions` section: `<id>: <accepted|rejected|superseded|fix|defer|reject> - <reason>`. The reason is never blank.
public record Disposition(FindingId id, Resolution resolution, String reason) {
    public Disposition {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(resolution, "resolution");
        if (reason == null || reason.isBlank()) throw new IllegalArgumentException("disposition " + id + " has no reason");
    }

    public enum Resolution {
        ACCEPTED, REJECTED, SUPERSEDED, FIX, DEFER, REJECT;

        public String key() {
            return name().toLowerCase(Locale.ROOT);
        }

        public static Optional<Resolution> of(String key) {
            return Arrays.stream(values()).filter(r -> r.key().equals(key)).findFirst();
        }
    }
}
