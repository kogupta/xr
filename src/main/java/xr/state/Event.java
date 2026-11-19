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

    /// Durable ownership transition; the complete resulting state is recorded on every change.
    record Ownership(ReviewId id, String action, String owner, long generation, String lineage,
                     String transfer, String from, String to, long expected) implements Event {
        public Ownership {
            Objects.requireNonNull(id);
            for (var value : List.of(action, owner, lineage, transfer, from, to)) Objects.requireNonNull(value);
            if (owner.isBlank() || generation < 1 || lineage.isBlank()) throw new IllegalArgumentException("invalid ownership");
        }
    }

    /// `ev: start` as xr wrote it before turns ran as systemd units: a turn's process launched, with its pid as the only liveness. Turn 1 also carries the [Opening] of the session, and no later turn does. A turn that has one is a legacy turn ([xr.session.Turn.Origin.Legacy]).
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
            opening.ifPresent(o -> settingsFit(o.kind(), settings));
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

    /// `ev: end`, the terminal state of a turn, appended by its supervisor (`xr run-turn`) after post-processing, or by the launcher when `systemd-run` failed (status launch-failed). `exit` is the harness's own exit code (124 when xr killed it at its time limit, `systemd-run`'s code for launch-failed); `session` is the harness's conversation id when the turn reported one; `envelope` is the saved `turn-<n>-envelope.json`. `recovered` marks the end `xr recover --finish` appends after a `lost`, the one transition allowed after it.
    ///
    /// Events written before turns ran as units have no `status`: exit 0 reads as done, anything else as failed ([#status]).
    record End(ReviewId id, TurnNo turn, Instant ts, int exit, Optional<SessionId> session, Optional<TurnStatus> recordedStatus, Optional<Path> envelope,
               boolean recovered) implements Event {
        public End {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(turn, "turn");
            Objects.requireNonNull(ts, "ts");
            Objects.requireNonNull(session, "session");
            Objects.requireNonNull(recordedStatus, "recordedStatus");
            Objects.requireNonNull(envelope, "envelope");
        }

        /// A legacy end: the exit code and the session only.
        public End(ReviewId id, TurnNo turn, Instant ts, int exit, Optional<SessionId> session) {
            this(id, turn, ts, exit, session, Optional.empty(), Optional.empty(), false);
        }

        public TurnStatus status() {
            return recordedStatus.orElse(exit == 0 ? TurnStatus.DONE : TurnStatus.FAILED);
        }
    }

    /// `ev: launch`, a turn reserved and its unit about to start: written inside the launch transaction before `systemd-run`, so the unit name is the turn's durable launch identity. `spec` is `turn-<n>-spec.json` with its sha-256; `harnessSession` is the conversation id xr chose itself (claude's `--session-id`). The launch of turn 1 opens the session ([Opening]); `settings` and `addDirs` are the turn's, as a legacy `start` carried them. `orchestrator` is the Claude Code session that launched it (CLAUDE_CODE_SESSION_ID), absent in launches written before 2026-11-10 and outside Claude Code.
    record Launch(ReviewId id, TurnNo turn, Instant ts, String unit, Path spec, String specSha256, Optional<Idem> idem, Optional<SessionId> harnessSession,
                  TurnSettings settings, List<Path> addDirs, Optional<Opening> opening, Optional<String> orchestrator) implements Event {
        public Launch {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(turn, "turn");
            Objects.requireNonNull(ts, "ts");
            if (unit == null || unit.isBlank()) throw new IllegalArgumentException("a launch names no unit");
            Objects.requireNonNull(spec, "spec");
            if (specSha256 == null || !Verdict.SHA256.matcher(specSha256).matches()) throw new IllegalArgumentException("specSha256 is not a sha-256 hex digest");
            Objects.requireNonNull(idem, "idem");
            Objects.requireNonNull(harnessSession, "harnessSession");
            Objects.requireNonNull(settings, "settings");
            addDirs = List.copyOf(addDirs);
            Objects.requireNonNull(opening, "opening");
            if (opening.isPresent() != turn.isFirst()) {
                throw new IllegalArgumentException(turn.isFirst() ? "the launch of turn 1 does not open the session" : "only the launch of turn 1 opens a session, not turn " + turn);
            }
            opening.ifPresent(o -> settingsFit(o.kind(), settings));
            Objects.requireNonNull(orchestrator, "orchestrator");
        }
    }

    /// An `--idem` key and the sha-256 of the request it was first used for (verb, normalised arguments, brief or message content).
    record Idem(String key, String identity) {
        public Idem {
            if (key == null || key.isBlank()) throw new IllegalArgumentException("an empty idempotency key");
            if (identity == null || !Verdict.SHA256.matcher(identity).matches()) throw new IllegalArgumentException("an idempotency identity is a sha-256 hex digest");
        }
    }

    /// `ev: start` of a launched turn: the supervisor started the harness. `pid` is the harness process, `invocation` the unit's InvocationID.
    record Started(ReviewId id, TurnNo turn, Instant ts, long pid, String invocation, Path log) implements Event {
        public Started {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(turn, "turn");
            Objects.requireNonNull(ts, "ts");
            Objects.requireNonNull(invocation, "invocation");
            Objects.requireNonNull(log, "log");
        }
    }

    /// `ev: harness-exit`, the harness process ended, before any post-processing. `killed` when xr killed it at its time limit.
    record HarnessExit(ReviewId id, TurnNo turn, Instant ts, int exit, boolean killed) implements Event {
        public HarnessExit {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(turn, "turn");
            Objects.requireNonNull(ts, "ts");
        }
    }

    /// `ev: lost`, the turn's unit stopped with no `end`: its supervisor died, or the launcher died before `systemd-run`. `result` and `execMainStatus` are systemd's, when it still had them.
    record Lost(ReviewId id, TurnNo turn, Instant ts, Optional<String> result, Optional<Integer> execMainStatus) implements Event {
        public Lost {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(turn, "turn");
            Objects.requireNonNull(ts, "ts");
            Objects.requireNonNull(result, "result");
            Objects.requireNonNull(execMainStatus, "execMainStatus");
        }
    }

    /// `ev: cancel`, `xr cancel` asked the turn's unit to stop.
    record Cancel(ReviewId id, TurnNo turn, Instant ts) implements Event {
        public Cancel {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(turn, "turn");
            Objects.requireNonNull(ts, "ts");
        }
    }

    /// `ev: answer`, `xr reply` answered every open question of turn `turn` (the turn that asked); it closes them for good. Never empty, one item per question.
    record Answer(ReviewId id, TurnNo turn, Instant ts, List<AnswerItem> answers, Optional<Idem> idem) implements Event {
        public Answer {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(turn, "turn");
            Objects.requireNonNull(ts, "ts");
            answers = List.copyOf(answers);
            if (answers.isEmpty()) throw new IllegalArgumentException("an answer event needs at least one answer");
            if (new HashSet<>(answers.stream().map(AnswerItem::question).toList()).size() != answers.size()) {
                throw new IllegalArgumentException("a question is answered twice");
            }
            Objects.requireNonNull(idem, "idem");
        }
    }

    record AnswerItem(xr.envelope.Envelope.QuestionId question, String text) {
        public AnswerItem {
            Objects.requireNonNull(question, "question");
            if (text == null || text.isBlank()) throw new IllegalArgumentException("an empty answer to " + question);
        }
    }

    /// `ev: breaker-reset`, `--reset-breaker` cleared the retry breaker of a session: failures before it no longer count.
    record BreakerReset(ReviewId id, Instant ts) implements Event {
        public BreakerReset {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(ts, "ts");
        }
    }

    /// The settings of a session's first turn must fit its kind: a chore turn has none, an agent turn runs in the session's ide mode with a thinking level.
    private static void settingsFit(Kind kind, TurnSettings settings) {
        switch (kind) {
            case Kind.Chore c when !(settings instanceof TurnSettings.Chore) -> throw new IllegalArgumentException("a chore turn has no thinking or ide");
            case Kind.Agent a when !(settings instanceof TurnSettings.Agent(var thinking, var ide) && ide == a.ide()) ->
                    throw new IllegalArgumentException("the first turn of an agent session runs in the session's ide mode with a thinking level");
            default -> { }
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
