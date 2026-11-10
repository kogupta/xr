package xr.session;

import xr.chore.Chore;
import xr.envelope.Envelope;
import xr.friction.FrictionKind;
import xr.json.Json;
import xr.plan.PlanRounds;
import xr.state.Event;
import xr.state.SessionId;
import xr.state.TurnNo;
import xr.state.TurnStatus;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/// What the supervisor does after the harness has exited, and `xr recover --finish` does for a turn whose supervisor died after it: parse the turn log, validate the envelope, verify a chore, and decide the turn's terminal status once, in this order of precedence: timeout; a non-zero harness exit (harness-failed when the log yields no session id and no parseable event, else failed); a missing or malformed envelope (malformed); the envelope's status failed, blocked or question; for done, a chore verification failure (failed: xr's check overrides the worker's done); else done.
public final class PostProcess {
    private PostProcess() {}

    /// The decision: the `end` status, the harness exit code, the session id, the saved envelope, the verdict event of a plan or review turn, and a chore's verification report.
    public record Finish(TurnStatus status, int exit, Optional<SessionId> session, Optional<Path> envelope, Optional<Event.Verdict> verdict,
                         Optional<String> verifyReport, Optional<String> malformed) {
        public Finish(TurnStatus status, int exit, Optional<SessionId> session, Optional<Path> envelope, Optional<Event.Verdict> verdict, Optional<String> verifyReport) {
            this(status, exit, session, envelope, verdict, verifyReport, Optional.empty());
        }

        /// The friction this end is, if any: a malformed envelope (with what was wrong) or a turn killed at its time limit.
        public Optional<Friction> friction(Review review, Optional<Duration> maxTime) {
            return switch (status) {
                case MALFORMED -> Optional.of(new Friction(FrictionKind.MALFORMED_ENVELOPE, xr.friction.Friction.a(review.kind().key()) + " envelope is malformed: " + malformed.orElse("no envelope")));
                case TIMEOUT -> Optional.of(new Friction(FrictionKind.TIMEOUT, xr.friction.Friction.a(review.kind().key()) + " turn was killed at --max-time" + maxTime.map(d -> " " + xr.friction.Friction.span(d)).orElse("")));
                default -> Optional.empty();
            };
        }
        /// The events of the decision, appended as one line: the verdict, then the end.
        public List<Event> events(Review review, TurnNo n, boolean recovered) {
            var out = new ArrayList<Event>();
            verdict.ifPresent(out::add);
            out.add(new Event.End(review.id(), n, Instant.now(), exit, session, Optional.of(status), envelope, recovered));
            return out;
        }
    }

    /// A kind of friction and its detail, as [xr.friction.FrictionLog#observed] takes them.
    public record Friction(FrictionKind kind, String detail) {}

    public static Finish finish(Review review, TurnNo n, TurnFile spec, int exit, boolean killed) throws IOException, InterruptedException {
        return finish(review, n, spec.planSha256(), exit, killed);
    }

    /// The decision for a turn whose plan file had sha-256 `planSha` at launch (a plan turn); `xr record` decides a recorded subagent report the same way.
    public static Finish finish(Review review, TurnNo n, Optional<String> planSha, int exit, boolean killed) throws IOException, InterruptedException {
        var result = review.harness().parse(review.runDir(), n.value());
        var session = result.sessionId().map(SessionId::new);
        if (killed) return new Finish(TurnStatus.TIMEOUT, exit, session, Optional.empty(), Optional.empty(), Optional.empty());
        if (exit != 0) {
            var started = result.sessionId().isPresent() || result.parsedEvents();
            return new Finish(started ? TurnStatus.FAILED : TurnStatus.HARNESS_FAILED, exit, session, Optional.empty(), Optional.empty(), Optional.empty());
        }
        var reading = Envelope.read(result, review.kind().expect());
        var verdict = review.kind().expect() == Envelope.Expect.VERDICT
                ? PlanRounds.verdictEvent(review, n, reading, planSha, Instant.now()) : Optional.<Event.Verdict>empty();
        return switch (reading) {
            case Envelope.Reading.Malformed m -> new Finish(TurnStatus.MALFORMED, exit, session, Optional.empty(), verdict, Optional.empty(), Optional.of(m.error()));
            case Envelope.Reading.Valid(var envelope) -> {
                var saved = review.runDir().resolve("turn-" + n + "-envelope.json");
                Files.writeString(saved, Json.write(Envelope.toJson(envelope)) + "\n");
                yield switch (envelope) {
                    case Envelope.Question q -> new Finish(TurnStatus.QUESTION, exit, session, Optional.of(saved), verdict, Optional.empty());
                    case Envelope.Blocked b -> new Finish(TurnStatus.BLOCKED, exit, session, Optional.of(saved), verdict, Optional.empty());
                    case Envelope.Failed f -> new Finish(TurnStatus.FAILED, exit, session, Optional.of(saved), verdict, Optional.empty());
                    case Envelope.Done d -> {
                        if (!(review.kind() instanceof Kind.Chore)) yield new Finish(TurnStatus.DONE, exit, session, Optional.of(saved), verdict, Optional.empty());
                        // the chore's own report is not trusted: xr checks the tree and runs the acceptance command itself
                        var check = Chore.verify(review.project(), review.runDir(), n.value());
                        Files.writeString(review.runDir().resolve("turn-" + n + "-verify.txt"), check.report() + "\n");
                        yield new Finish(check.passed() ? TurnStatus.DONE : TurnStatus.FAILED, exit, session, Optional.of(saved), verdict,
                                Optional.of(check.report()));
                    }
                };
            }
        };
    }
}
