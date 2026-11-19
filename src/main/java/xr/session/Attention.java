package xr.session;

import xr.harness.HarnessName;
import xr.state.Event;
import xr.state.History;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/// Whether a session needs its orchestrator, as `xr list --json` reports it: its latest turn asked an open question, is blocked, failed (failed, harness-failed, launch-failed, malformed or timeout), was lost, or stalled. A cancelled turn, a done turn and a running one that makes progress need nothing.
public final class Attention {
    private Attention() {}

    public enum Need {
        QUESTION, BLOCKED, FAILED, STALLED, LOST;

        public String key() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    /// What the latest turn of `r` needs, if anything. A one-shot check: a running turn of a harness that streams its log has stalled when its log and `.err` have not changed for `stall` since the later of its start and their last change.
    public static Optional<Need> of(History h, Review r, Turn t, Duration stall, Instant now) throws IOException {
        return switch (t.phase()) {
            case LOST -> Optional.of(Need.LOST);
            case ENDED -> {
                if (t.origin() instanceof Turn.Origin.Legacy) yield Optional.empty();
                yield switch (t.end().orElseThrow().status()) {
                    case QUESTION -> h.answer(r.id(), t.n()).isEmpty() ? Optional.of(Need.QUESTION) : Optional.empty();
                    case BLOCKED -> Optional.of(Need.BLOCKED);
                    case FAILED, HARNESS_FAILED, LAUNCH_FAILED, MALFORMED, TIMEOUT -> Optional.of(Need.FAILED);
                    case DONE -> Optional.empty();
                };
            }
            case RUNNING -> stalled(r, t, stall, now) ? Optional.of(Need.STALLED) : Optional.empty();
            case LAUNCHED, CANCELLING, CANCELLED, LEGACY -> Optional.empty();
        };
    }

    static boolean stalled(Review r, Turn t, Duration stall, Instant now) throws IOException {
        if (!Outcomes.streams(r) || t.progress().harnessExit().isPresent()) return false;
        var last = t.progress().start().map(Event.Started::ts).orElse(t.started());
        for (var p : new Path[] {t.log(), r.runDir().resolve("turn-" + t.n() + ".err")}) {
            if (Files.exists(p)) {
                var m = Files.getLastModifiedTime(p).toInstant();
                if (m.isAfter(last)) last = m;
            }
        }
        return Duration.between(last, now).compareTo(stall) >= 0;
    }

    /// The command to run next for a session that needs attention.
    static String next(History h, Review r, Turn t, Need need, Duration stall) {
        if (r.harness().id() == HarnessName.CC_SUBAGENT) {
            return need == Need.QUESTION ? "answer the subagent with SendMessage, then record its next report" : "xr result " + r.id();
        }
        var known = Outcomes.next(h, r, t, need == Need.STALLED, Outcomes.envelope(r, t));
        if (known.isPresent()) return known.get();
        return switch (need) {
            case BLOCKED -> "xr result " + r.id() + ", then xr ask " + r.id() + " <message> once it can proceed";
            case FAILED -> "xr result " + r.id() + " (and xr status " + r.id() + ")";
            case QUESTION, STALLED, LOST -> "xr status " + r.id();
        };
    }

    /// One session as `xr list --json` prints it.
    public static Map<String, Object> json(History h, Review r, Duration stall, Instant now) throws IOException {
        var t = r.latest();
        var need = of(h, r, t, stall, now);
        var m = new LinkedHashMap<String, Object>();
        m.put("id", r.id().value());
        m.put("kind", r.kind().key());
        m.put("harness", r.harness().name());
        m.put("model", r.model());
        m.put("title", r.title());
        m.put("project", r.project().toString());
        m.put("turns", r.turns().size());
        m.put("turn", t.n().value());
        m.put("state", need.orElse(null) == Need.STALLED ? "stalled" : t.stateKey());
        m.put("attention", need.map(Need::key).orElse(null));
        m.put("next", need.map(n -> next(h, r, t, n, stall)).orElse(null));
        m.put("verdict", t.phase() == Turn.Phase.ENDED
                ? h.verdict(r.id(), t.n()).map(v -> v.valid().map(pv -> pv.decision().name()).orElse("MALFORMED")).orElse(null)
                : null);
        m.put("orchestrator", r.turns().getFirst().launch().flatMap(Event.Launch::orchestrator).orElse(null));
        var ownership = xr.state.Ownership.current(h, r.id());
        m.put("owner", ownership.map(Event.Ownership::owner).orElse(null));
        m.put("generation", ownership.map(Event.Ownership::generation).orElse(null));
        m.put("lineage", ownership.map(Event.Ownership::lineage).orElse(null));
        m.put("pendingTransfer", ownership.filter(o -> o.action().equals("prepare") || o.action().equals("finalize"))
                .map(o -> Map.of("id", o.transfer(), "phase", o.action(), "from", o.from(), "to", o.to(), "expected", o.expected())).orElse(null));
        m.put("ts", t.end().map(Event.End::ts).or(() -> t.progress().lost().map(Event.Lost::ts)).orElse(t.started()).toString());
        return m;
    }
}
