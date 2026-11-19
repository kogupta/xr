package xr.friction;

import xr.chore.Chore;
import xr.json.Json;
import xr.state.ReviewId;
import xr.state.TurnNo;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/// One line of `friction.jsonl`: something that went wrong in or around xr (`ev: friction`), or a fix recorded for a fingerprint (`ev: friction-resolve`). The file sits beside `reviews.jsonl`, under the same lock; it is a log of its own, so the event log keeps only what the turn state machine reads, and an older xr reading `reviews.jsonl` never meets an event it does not know.
public sealed interface Friction {
    Instant ts();

    /// Where an occurrence came from: xr itself, or `xr friction add` (the Claude Code side).
    enum Source {
        XR, BRIDGE;

        public String key() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /// `ev: friction`. `harness` and `model` are the session's when it has one, else what the command named (`--model`); `orchestrator` is the orchestrator that ran the command: CLAUDE_CODE_SESSION_ID, else XR_OWNER. `fingerprint` is [#fingerprint] of the kind and detail, so occurrences that differ only in ids, paths and numbers group together.
    record Occurred(Instant ts, FrictionKind kind, Source source, Optional<String> harness, Optional<String> model, Optional<ReviewId> session, Optional<TurnNo> turn,
                    Optional<String> orchestrator, String detail, String fingerprint) implements Friction {
        public Occurred {
            Objects.requireNonNull(ts, "ts");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(source, "source");
            Objects.requireNonNull(harness, "harness");
            Objects.requireNonNull(model, "model");
            Objects.requireNonNull(session, "session");
            Objects.requireNonNull(turn, "turn");
            Objects.requireNonNull(orchestrator, "orchestrator");
            Objects.requireNonNull(detail, "detail");
            if (fingerprint == null || !fingerprint.startsWith(kind.key() + "-")) throw new IllegalArgumentException("a fingerprint starts with its kind");
        }

        /// An occurrence with its fingerprint computed from the kind and the detail, the detail cut to its first line and [#DETAIL_MAX] characters.
        public static Occurred of(Instant ts, FrictionKind kind, Source source, Optional<String> harness, Optional<String> model, Optional<ReviewId> session,
                                  Optional<TurnNo> turn, Optional<String> orchestrator, String detail) {
            var d = shortDetail(detail);
            return new Occurred(ts, kind, source, harness, model, session, turn, orchestrator, d, Friction.fingerprint(kind, d));
        }
    }

    /// `ev: friction-resolve`: the fix for a fingerprint, committed as `commit`. Occurrences after `ts` show the fingerprint as regressed.
    record Resolved(Instant ts, String fingerprint, String commit, Optional<String> note) implements Friction {
        static final Pattern COMMIT = Pattern.compile("[0-9a-f]{7,40}");

        public Resolved {
            Objects.requireNonNull(ts, "ts");
            Objects.requireNonNull(fingerprint, "fingerprint");
            if (commit == null || !COMMIT.matcher(commit).matches()) throw new IllegalArgumentException("a commit is 7 to 40 lowercase hex digits: " + commit);
            Objects.requireNonNull(note, "note");
        }
    }

    int DETAIL_MAX = 300;

    /// "a review", "an impl": the article and the word, for details.
    static String a(String word) {
        return (word.matches("(?i)[aeiou].*") ? "an " : "a ") + word;
    }

    /// `45m`, or `90s` for a span that is not whole minutes.
    static String span(java.time.Duration d) {
        return d.toSeconds() % 60 == 0 ? d.toMinutes() + "m" : d.toSeconds() + "s";
    }

    static String shortDetail(String detail) {
        var first = detail == null ? "" : detail.strip().lines().findFirst().orElse("").strip();
        return first.length() > DETAIL_MAX ? first.substring(0, DETAIL_MAX) : first;
    }

    /// The detail with what varies between occurrences of one problem replaced: session ids, UUIDs, absolute paths, hex digests, numbers and quoted values. Lower case, spaces collapsed.
    static String normalize(String detail) {
        var s = detail.toLowerCase(Locale.ROOT);
        s = s.replaceAll("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", "<uuid>");
        s = s.replaceAll("(?<![\\w/.-])(?:~|\\.{0,2})/[^\\s:;,'\"`)]*", "<path>");
        s = s.replaceAll("\\b\\d{8}-\\d{6}(?:-\\d+)?\\b", "<id>");
        s = s.replaceAll("\\b(?=[0-9a-f]*\\d)[0-9a-f]{7,64}\\b", "<hex>");
        // a quoted identifier (a field, a flag, a verb) names the problem and stays; any other quoted value varies and goes
        s = Pattern.compile("'([^']*)'|\"([^\"]*)\"|`([^`]*)`").matcher(s).replaceAll(m -> {
            var inner = m.group(1) != null ? m.group(1) : m.group(2) != null ? m.group(2) : m.group(3);
            return IDENTIFIER.matcher(inner).matches() ? java.util.regex.Matcher.quoteReplacement(m.group()) : "<q>";
        });
        s = s.replaceAll("\\d+", "<n>");
        return s.replaceAll("\\s+", " ").strip();
    }

    /// A word of letters, `_` and `-`, as schema fields, flags and verbs are named.
    Pattern IDENTIFIER = Pattern.compile("-{0,2}[a-z][a-z_-]{0,39}");

    /// `<kind>-<8 hex>`: the sha-256 of the kind and the normalised detail, cut to 8 hex digits. Stable across xr versions as long as [#normalize] is.
    static String fingerprint(FrictionKind kind, String detail) {
        var sha = Chore.sha256((kind.key() + "\n" + normalize(detail)).getBytes(StandardCharsets.UTF_8));
        return kind.key() + "-" + sha.substring(0, 8);
    }

    static String render(Friction f) {
        var m = new LinkedHashMap<String, Object>();
        switch (f) {
            case Occurred o -> {
                m.put("ev", "friction");
                m.put("ts", o.ts().toString());
                m.put("kind", o.kind().key());
                m.put("source", o.source().key());
                o.harness().ifPresent(h -> m.put("harness", h));
                o.model().ifPresent(x -> m.put("model", x));
                o.session().ifPresent(s -> m.put("session", s.value()));
                o.turn().ifPresent(t -> m.put("turn", t.value()));
                o.orchestrator().ifPresent(x -> m.put("orchestrator", x));
                m.put("detail", o.detail());
                m.put("fingerprint", o.fingerprint());
            }
            case Resolved r -> {
                m.put("ev", "friction-resolve");
                m.put("ts", r.ts().toString());
                m.put("fingerprint", r.fingerprint());
                m.put("commit", r.commit());
                r.note().ifPresent(n -> m.put("note", n));
            }
        }
        return Json.write(m);
    }

    /// One line of `friction.jsonl`; anything else is an [IllegalArgumentException] and the reader skips the line.
    static Friction parse(String line) {
        if (!(Json.tryParse(line).orElse(null) instanceof Json.Obj o)) throw new IllegalArgumentException("not a JSON object");
        var ts = Instant.parse(req(o, "ts"));
        return switch (req(o, "ev")) {
            case "friction" -> {
                var key = req(o, "kind");
                var kind = FrictionKind.of(key).orElseThrow(() -> new IllegalArgumentException("unknown friction kind '" + key + "'"));
                var source = switch (Optional.ofNullable(o.str("source")).orElse("xr")) {
                    case "xr" -> Source.XR;
                    case "bridge" -> Source.BRIDGE;
                    default -> throw new IllegalArgumentException("unknown friction source");
                };
                Optional<TurnNo> turn = o.get("turn") instanceof Json.Num(var n) ? Optional.of(new TurnNo((int) n)) : Optional.empty();
                yield new Occurred(ts, kind, source, opt(o, "harness"), opt(o, "model"), opt(o, "session").map(ReviewId::new), turn, opt(o, "orchestrator"),
                        req(o, "detail"), req(o, "fingerprint"));
            }
            case "friction-resolve" -> new Resolved(ts, req(o, "fingerprint"), req(o, "commit"), opt(o, "note"));
            default -> throw new IllegalArgumentException("unknown event");
        };
    }

    private static String req(Json.Obj o, String key) {
        var s = o.str(key);
        if (s == null) throw new IllegalArgumentException("missing field '" + key + "'");
        return s;
    }

    private static Optional<String> opt(Json.Obj o, String key) {
        return Optional.ofNullable(o.str(key));
    }

    /// The fields of an occurrence as `xr health --json` prints an example.
    static Map<String, Object> example(Occurred o) {
        var m = new LinkedHashMap<String, Object>();
        m.put("ts", o.ts().toString());
        m.put("detail", o.detail());
        m.put("session", o.session().map(ReviewId::value).orElse(null));
        m.put("turn", o.turn().map(TurnNo::value).orElse(null));
        return m;
    }
}
