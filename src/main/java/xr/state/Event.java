package xr.state;

import xr.ide.Ide;
import xr.model.Effort;
import xr.plan.Disposition;
import xr.plan.EvidenceCheck;
import xr.plan.FindingId;
import xr.plan.PlanVerdict;
import xr.session.Kind;

import java.nio.file.Path;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/// One line of reviews.jsonl, the append-only event log. Each record is one `ev` value; [EventCodec] is the one place that reads and writes them. The compact constructors hold the rules a line must keep, so an event that breaks them cannot be built, read or written.
public sealed interface Event {
    ReviewId id();

    /// `ev: start`, a turn's process launched. Turn 1 also carries the [Opening] of the session, and no later turn does.
    record Start(ReviewId id, TurnNo turn, Instant ts, long pid, Optional<Instant> pidStart, Path log, Optional<List<Path>> addDirs, TurnSettings settings,
                 Optional<Opening> opening) implements Event {
        public Start {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(turn, "turn");
            Objects.requireNonNull(ts, "ts");
            Objects.requireNonNull(pidStart, "pidStart");
            Objects.requireNonNull(log, "log");
            Objects.requireNonNull(settings, "settings");
            Objects.requireNonNull(opening, "opening");
            addDirs = addDirs.map(List::copyOf);
            if (opening.isPresent() != turn.isFirst()) {
                throw new IllegalArgumentException(turn.isFirst() ? "the start of turn 1 names no kind, harness, model, project, title or runDir"
                        : "only the start of turn 1 opens a session, not turn " + turn);
            }
            opening.ifPresent(o -> {
                switch (o.kind()) {
                    case Kind.Chore c when !(settings instanceof TurnSettings.Chore) -> throw new IllegalArgumentException("a chore turn has no thinking or ide");
                    case Kind.Agent a when !(settings instanceof TurnSettings.Agent(var thinking, var ide) && ide == a.ide()) ->
                            throw new IllegalArgumentException("the first turn of an agent session runs in the session's ide mode with a thinking level");
                    default -> { }
                }
            });
        }
    }

    /// What a session is, fixed by its first turn: the kind (with its harness, starting ide mode and plan file), the model id, the project, the title and the run directory.
    record Opening(Kind kind, String model, Path project, String title, Path runDir) {
        public Opening {
            Objects.requireNonNull(kind, "kind");
            if (model == null || model.isBlank()) throw new IllegalArgumentException("the session names no model");
            Objects.requireNonNull(project, "project");
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(runDir, "runDir");
        }

        public AgentRef reviewer() {
            return new AgentRef(kind.harness().id(), model);
        }
    }

    /// The per-turn settings: an agent turn has a thinking level and an ide mode, a chore turn neither (its agy model id carries its effort).
    sealed interface TurnSettings {
        record Agent(Effort thinking, Ide ide) implements TurnSettings {
            public Agent {
                Objects.requireNonNull(thinking, "thinking");
                Objects.requireNonNull(ide, "ide");
            }
        }

        record Chore() implements TurnSettings {}

        /// The thinking level of an agent turn; none for a chore turn.
        default Optional<Effort> effort() {
            return this instanceof Agent(var t, var i) ? Optional.of(t) : Optional.empty();
        }
    }

    /// `ev: end`, a turn's process exited (or was killed). `session` is the harness's conversation id when the turn reported one.
    record End(ReviewId id, TurnNo turn, Instant ts, int exit, Optional<SessionId> session) implements Event {
        public End {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(turn, "turn");
            Objects.requireNonNull(ts, "ts");
            Objects.requireNonNull(session, "session");
        }
    }

    /// `ev: verdict`, the verdict a review or plan turn ended with. `ts` is absent in events written before 2026-11-10 (the turn's end time stands in for it, see [History#verdictTime]); `planSha256` is the plan file's hash for a plan round.
    record Verdict(ReviewId id, TurnNo turn, Optional<Instant> ts, Outcome outcome, Optional<String> planSha256) implements Event {
        static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

        public Verdict {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(turn, "turn");
            Objects.requireNonNull(ts, "ts");
            Objects.requireNonNull(outcome, "outcome");
            Objects.requireNonNull(planSha256, "planSha256");
            planSha256.ifPresent(s -> {
                if (!SHA256.matcher(s).matches()) throw new IllegalArgumentException("planSha256 is not a sha-256 hex digest: " + s);
            });
        }

        /// AGREE, REVISE, BLOCKED or MALFORMED, as `xr status` prints it.
        public String label() {
            return switch (outcome) {
                case Outcome.Valid v -> v.verdict().decision().name();
                case Outcome.Malformed m -> MALFORMED;
            };
        }

        public Optional<PlanVerdict> valid() {
            return outcome instanceof Outcome.Valid(var v, var e) ? Optional.of(v) : Optional.empty();
        }

        /// The findings of a valid verdict, none for a malformed one.
        public List<xr.plan.Finding> findings() {
            return valid().map(PlanVerdict::findings).orElse(List.of());
        }

        public Optional<EvidenceCheck.Result> evidenceCheck(FindingId f) {
            return outcome instanceof Outcome.Valid(var v, var checks) ? Optional.ofNullable(checks.get(f)) : Optional.empty();
        }
    }

    String MALFORMED = "MALFORMED";

    /// A verdict as recorded: valid, with the evidence check of each finding that had one when it was recorded, or malformed with the parse error.
    sealed interface Outcome {
        record Valid(PlanVerdict verdict, Map<FindingId, EvidenceCheck.Result> evidence) implements Outcome {
            public Valid {
                Objects.requireNonNull(verdict, "verdict");
                evidence = Map.copyOf(evidence);
                var ids = verdict.findings().stream().map(xr.plan.Finding::id).toList();
                for (var f : evidence.keySet()) {
                    if (!ids.contains(f)) throw new IllegalArgumentException("an evidence check for " + f + ", which is not a finding of the verdict");
                }
            }
        }

        record Malformed(String error) implements Outcome {
            public Malformed {
                Objects.requireNonNull(error, "error");
            }
        }
    }

    /// `ev: dispositions`, the answers to the open findings that an `xr ask` sent with turn `turn`. Never empty, one line per finding.
    record Dispositions(ReviewId id, TurnNo turn, List<Disposition> items) implements Event {
        public Dispositions {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(turn, "turn");
            items = List.copyOf(items);
            if (items.isEmpty()) throw new IllegalArgumentException("a dispositions event needs at least one item");
            unique(items.stream().map(Disposition::id).toList());
        }
    }

    /// `ev: label`, an agent's judgement of some findings of a review (`xr label`). Never empty, one item per finding.
    record Label(ReviewId id, Instant ts, AgentRef source, List<LabelItem> items) implements Event {
        public Label {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(ts, "ts");
            Objects.requireNonNull(source, "source");
            items = List.copyOf(items);
            if (items.isEmpty()) throw new IllegalArgumentException("a label event needs at least one item");
            unique(items.stream().map(LabelItem::id).toList());
        }
    }

    /// One labelled finding: accept or reject, and on what basis.
    record LabelItem(FindingId id, Judgement label, Basis basis) {
        public LabelItem {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(label, "label");
            Objects.requireNonNull(basis, "basis");
        }
    }

    enum Judgement {
        ACCEPT, REJECT;

        public String key() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }

        public static Optional<Judgement> of(String key) {
            return java.util.Arrays.stream(values()).filter(j -> j.key().equals(key)).findFirst();
        }
    }

    /// `verified`: the labeller re-checked the cited code itself; `outcome`: a later commit changed the cited lines (see [xr.plan.Outcome]); `unverified`: neither. Only the first two count towards precision.
    enum Basis {
        VERIFIED, OUTCOME, UNVERIFIED;

        public String key() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }

        public static Optional<Basis> of(String key) {
            return java.util.Arrays.stream(values()).filter(b -> b.key().equals(key)).findFirst();
        }

        public boolean independent() {
            return this != UNVERIFIED;
        }
    }

    private static void unique(List<FindingId> ids) {
        if (new HashSet<>(ids).size() != ids.size()) throw new IllegalArgumentException("a finding id appears twice: " + ids);
    }
}
