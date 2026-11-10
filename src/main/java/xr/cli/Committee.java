package xr.cli;

import xr.json.Json;
import xr.model.ModelArg;
import xr.plan.PlanVerdict;
import xr.session.Kind;
import xr.session.Outcomes;
import xr.session.Review;
import xr.session.Reviews;
import xr.session.Slots;
import xr.session.Turn;
import xr.session.Waiter;
import xr.state.Event;
import xr.state.History;
import xr.state.ReviewId;
import xr.state.TurnNo;
import xr.state.TurnStatus;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/// `xr committee --profiles <a>,<b> --project <abs dir> [--plan <abs file>] [--title <t>] [--add-dir ...] [--max-time 45m] [--ide ...] <brief.md | ->`: the same review brief (a plan review with `--plan`) on two profiles, detached; once both have ended, each gets the other's verdict for one cross-rebuttal round; then both final verdicts are printed. Exit 0 when both are AGREE; else the first non-zero code in profile order: a turn that did not end done gives its own code, a REVISE 3, a BLOCKED 4.
///
/// Each launch carries an `--idem` key of this committee, which is how it finds its sessions; the reviewers wait in the event log like any `xr wait`, so the committee is one blocking command to run in the background.
public final class Committee {
    private Committee() {}

    static final List<String> PASSED = List.of("project", "add-dir", "max-time", "ide", "plan");

    public static int run(Flags f) throws IOException, InterruptedException {
        var names = List.of(f.required("profiles", "two profile names, a,b").split(","));
        if (names.size() != 2 || names.getFirst().equals(names.getLast()) || names.stream().anyMatch(String::isBlank)) {
            throw new UserError("--profiles takes two different profile names, a,b");
        }
        if (f.positional().size() != 1) throw new UserError("committee takes exactly one brief file (or - for stdin)");
        var kind = f.get("plan").isPresent() ? Kind.Name.PLAN : Kind.Name.REVIEW;
        var profiles = new ArrayList<Profiles.Profile>();
        for (var n : names) {
            var p = Profiles.named(n);
            if (!p.kinds().contains(kind)) throw new UserError("profile " + p.name() + " is for " + String.join(", ", p.kindKeys()) + ", not " + kind.key());
            profiles.add(p);
        }
        var harness = ((ModelArg.Prefixed) ModelArg.parse(profiles.getFirst().model())).harness();
        if (harness == ((ModelArg.Prefixed) ModelArg.parse(profiles.getLast().model())).harness() && Slots.capacity(Reviews.CONFIG, harness) < 2) {
            throw new UserError("both profiles run in " + harness.key() + ", which has " + Slots.capacity(Reviews.CONFIG, harness) + " slot(s); raise " + harness.key()
                    + "= in " + Reviews.CONFIG.resolve(Slots.FILE) + " or pick profiles of two harnesses");
        }
        // a brief on stdin is read once, for both launches
        var brief = f.positional().getFirst().equals("-") ? java.nio.file.Files.writeString(java.nio.file.Files.createTempFile("xr-committee", ".md"),
                Args.readArg("-", true)).toString() : f.positional().getFirst();
        var key = "committee-" + UUID.randomUUID();
        var ids = new ArrayList<ReviewId>();
        var turns = new ArrayList<TurnNo>();
        for (int i = 0; i < 2; i++) {
            var named = new LinkedHashMap<String, String>();
            named.put("profile", profiles.get(i).name());
            for (var k : PASSED) f.get(k).ifPresent(v -> named.put(k, v));
            named.put("title", f.get("title").orElse(Args.firstLine(Args.readArg(brief, true))) + " [committee " + profiles.get(i).name() + "]");
            named.put("detach", "true");
            named.put("idem", key + "-" + i);
            try {
                Commands.start(new Flags(named, List.of(brief)), kind);
            } catch (UserError e) {
                if (!ids.isEmpty()) System.err.println("xr: " + ids.getFirst() + " (" + profiles.getFirst().name() + ") is running; xr cancel " + ids.getFirst() + " to stop it");
                throw e;
            }
            var launch = Reviews.LOG.readQuietly().launchWithKey(key + "-" + i).orElseThrow();
            ids.add(launch.id());
            turns.add(launch.turn());
        }
        var first = await(ids, turns);
        var firstExit = verdictExit(first, profiles);
        // two AGREE verdicts have no findings to rebut; a turn that did not end done has no verdict to send
        if (firstExit.isEmpty() || !allDone(first)) {
            print(first, profiles);
            return firstExit.orElse(ExitCode.OK.code);
        }
        // neither rebuttal launches when another ask has moved either session on; each ask checks its own session again under the lock
        var now = Reviews.LOG.readQuietly();
        for (int i = 0; i < 2; i++) {
            var at = now.find(ids.get(i)).latest().n();
            if (!at.equals(turns.get(i))) {
                throw new UserError(ids.get(i) + " is at turn " + at + ", not the committee's turn " + turns.get(i) + "; another ask moved it on, so the committee stops before its rebuttal");
            }
        }
        var rebuttals = new ArrayList<TurnNo>();
        for (int i = 0; i < 2; i++) {
            var other = first.get(1 - i);
            var message = rebuttal(profiles.get(1 - i), other.history(), other.review(), other.turn());
            var named = new LinkedHashMap<String, String>();
            named.put("detach", "true");
            named.put("idem", key + "-r" + i);
            try {
                Commands.ask(new Flags(named, List.of(ids.get(i).value(), message)), Optional.of(new Commands.Rebuttal(turns.get(i))));
            } catch (UserError e) {
                if (!rebuttals.isEmpty()) System.err.println("xr: the rebuttal of " + ids.getFirst() + " (" + profiles.getFirst().name() + ") is running; xr cancel " + ids.getFirst() + " to stop it");
                throw e;
            }
            rebuttals.add(Reviews.LOG.readQuietly().launchWithKey(key + "-r" + i).map(Event.Launch::turn).orElseThrow());
        }
        var last = await(ids, rebuttals);
        print(last, profiles);
        return verdictExit(last, profiles).orElse(ExitCode.OK.code);
    }

    record Settled(History history, Review review, Turn turn) {}

    /// Waits for the committee's own turn of each session (the turn its launch reserved, never a later one another ask started) to end.
    static List<Settled> await(List<ReviewId> ids, List<TurnNo> turns) throws IOException, InterruptedException {
        var targets = new ArrayList<Waiter.Target>();
        for (int i = 0; i < ids.size(); i++) targets.add(new Waiter.Target(ids.get(i), turns.get(i)));
        var outcome = new Waiter(Reviews.LOG, Turns.units(), System.err).await(targets, Waiter.For.END, true, Optional.empty(), Waiter.STALL);
        return outcome.views().stream().map(v -> new Settled(outcome.history(), v.review(), v.turn())).toList();
    }

    static boolean allDone(List<Settled> s) {
        return s.stream().allMatch(x -> x.turn().end().map(e -> e.status() == TurnStatus.DONE).orElse(false));
    }

    /// Empty when both turns ended done with AGREE; else the first non-zero code in profile order.
    static Optional<Integer> verdictExit(List<Settled> settled, List<Profiles.Profile> profiles) {
        for (var s : settled) {
            var code = Outcomes.exitCode(s.history(), s.review(), s.turn(), false);
            if (code == ExitCode.OK.code) {
                code = s.history().verdict(s.review().id(), s.turn().n()).flatMap(Event.Verdict::valid).map(v -> PlanVerdict.exitCode(v).code).orElse(ExitCode.MALFORMED.code);
            }
            if (code != ExitCode.OK.code) return Optional.of(code);
        }
        return Optional.empty();
    }

    static void print(List<Settled> settled, List<Profiles.Profile> profiles) {
        for (int i = 0; i < settled.size(); i++) {
            var s = settled.get(i);
            IO.println("== " + profiles.get(i).name() + " (" + profiles.get(i).model() + ")");
            IO.println(Outcomes.describe(s.history(), s.review(), s.turn(), false, Waiter.STALL));
            IO.println();
        }
    }

    /// The other reviewer's verdict, for one cross-rebuttal round.
    static String rebuttal(Profiles.Profile other, History h, Review review, Turn turn) {
        var verdict = h.verdict(review.id(), turn.n()).flatMap(Event.Verdict::valid).map(v -> Json.write(PlanVerdict.toJson(v))).orElse("(no valid verdict)");
        return "Another reviewer, profile " + other.name() + " (" + other.model() + "), reviewed the same brief. Its verdict:\n\n```json\n" + verdict + "\n```\n\n"
                + "This is the one cross-rebuttal round. Check each of its findings against the code yourself and say which you accept and which you reject, with evidence. "
                + "Then give your final verdict in the envelope: keep your own findings that still hold, add the other reviewer's findings you now accept under your next unused ids, "
                + "and drop your findings that its review refutes.";
    }
}
