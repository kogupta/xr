package xr.plan;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/// One finding of a verdict, field for field the `findings` item of plan-verdict.schema.json ([#FIELDS] are its property names; PlanVerdictSchemaTest keeps them in step).
public record Finding(FindingId id, Severity severity, String claim, String evidence, String requiredChange) {
    /// The JSON property names, in record component order.
    public static final List<String> FIELDS = List.of("id", "severity", "claim", "evidence", "required_change");

    public Finding {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(severity, "severity");
        Objects.requireNonNull(claim, "claim");
        Objects.requireNonNull(evidence, "evidence");
        Objects.requireNonNull(requiredChange, "requiredChange");
    }

    /// The `severity` values of plan-verdict.schema.json.
    public enum Severity {
        BLOCKING, MAJOR, MINOR;

        public String key() {
            return name().toLowerCase(Locale.ROOT);
        }

        public static Optional<Severity> of(String key) {
            return Arrays.stream(values()).filter(s -> s.key().equals(key)).findFirst();
        }
    }
}
