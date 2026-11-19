package xr.session;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import xr.chore.Chore;
import xr.cli.Env;
import xr.friction.Friction;
import xr.friction.FrictionKind;
import xr.friction.FrictionLog;
import xr.state.Event;
import xr.state.History;
import xr.state.ReviewId;
import xr.state.StateLog;
import xr.state.TurnNo;
import xr.state.TurnStatus;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/// End to end with the fake harness: the real launcher, `systemd-run --user`, `xr run-turn`, the event log, `reply`, `wait`, `cancel` and `recover`, each xr call in its own JVM. Units are named `xrtest-<random>-<n>-...`, and the state and config directories are temporary. The tests fail, not skip, when the user manager is not running: systemd is a requirement.
class EndToEndTest {
    static final String PREFIX = "xrtest-" + HexFormat.of().toHexDigits(ThreadLocalRandom.current().nextInt());
    static final AtomicInteger SEQ = new AtomicInteger();

    static final String QUESTION = """
            {"status":"question","summary":"need a choice","questions":[{"id":"Q1","question":"Which table?","options":["a","b"]}]}""";
    static final String DONE = """
            {"status":"done","summary":"did it","report":{"files_modified":["out.txt"],"report_path":null}}""";

    @TempDir
    Path home;
    Path project;
    Path brief;
    String unitPrefix;

    @BeforeAll
    static void userManagerRuns() throws Exception {
        var p = new ProcessBuilder("systemctl", "--user", "is-system-running").redirectErrorStream(true).start();
        var state = new String(p.getInputStream().readAllBytes()).strip();
        p.waitFor();
        assertTrue(state.equals("running") || state.equals("degraded"), "the systemd user manager is not running (" + state + "); xr needs it");
    }

    @AfterAll
    static void stopTestUnits() throws Exception {
        for (var verb : List.of("stop", "reset-failed")) {
            new ProcessBuilder("systemctl", "--user", verb, PREFIX + "-*").redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor();
        }
    }

    @BeforeEach
    void dirs() throws IOException {
        project = Files.createDirectories(home.resolve("proj"));
        brief = Files.writeString(home.resolve("brief.md"), "# the task\n");
        unitPrefix = PREFIX + "-" + SEQ.incrementAndGet();
    }

    record Run(int exit, String out, String err) {}

    Run xr(Map<String, String> env, String... args) throws Exception {
        var cmd = new ArrayList<>(List.of(Env.java(), "-cp", Env.classpath(), "xr.Xr"));
        cmd.addAll(List.of(args));
        var out = Files.createTempFile(home, "out", ".txt");
        var err = Files.createTempFile(home, "err", ".txt");
        var pb = new ProcessBuilder(cmd).directory(home.toFile()).redirectOutput(out.toFile()).redirectError(err.toFile());
        var e = pb.environment();
        List.of("XR_TEST_HALT_AT", "XR_DRY_RUN", "XR_STALL_S", "XR_NO_IDE", "XR_OWNER", "XR_GENERATION", "XR_LINEAGE").forEach(e::remove);
        e.put("XDG_STATE_HOME", home.resolve("state").toString());
        e.put("XDG_CONFIG_HOME", home.resolve("config").toString());
        e.put("XR_UNIT_PREFIX", unitPrefix);
        e.put("XR_FAKE_HARNESS", "1");
        e.put("XR_KILL_GRACE_S", "1");
        e.put("XR_PARSE_BUDGET_S", "5");
        e.put("XR_ACCEPTANCE_TIMEOUT_S", "60");
        e.putAll(env);
        var p = pb.start();
        if (!p.waitFor(120, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            fail("xr " + String.join(" ", args) + " did not finish within 120s");
        }
        return new Run(p.exitValue(), Files.readString(out), Files.readString(err));
    }

    Run xr(String... args) throws Exception {
        return xr(Map.of(), args);
    }

    Path script(String... turns) throws IOException {
        return Files.writeString(home.resolve("script.json"), "{\"turns\":[" + String.join(",", turns) + "]}");
    }

    static String turn(String session, String more) {
        return "{" + (session == null ? "" : "\"session\":\"" + session + "\",") + more + "}";
    }

    List<String> impl(Path script, String... more) {
        var args = new ArrayList<>(List.of("impl", "--model", "fake:" + script, "--thinking", "low", "--project", project.toString(), "--ide", "off"));
        args.addAll(List.of(more));
        args.add(brief.toString());
        return args;
    }

    Run run(List<String> args) throws Exception {
        return xr(args.toArray(String[]::new));
    }

    Run run(Map<String, String> env, List<String> args) throws Exception {
        return xr(env, args.toArray(String[]::new));
    }

    StateLog log() {
        return StateLog.in(home.resolve("state/xr"));
    }

    History history() throws IOException {
        return log().readQuietly();
    }

    /// The one session of this test (or the latest).
    ReviewId session() throws IOException {
        return history().find(java.util.Optional.empty()).id();
    }

    Turn latest() throws IOException {
        return history().find(session()).latest();
    }

    void until(String what, Predicate<History> condition) throws Exception {
        var deadline = Instant.now().plusSeconds(30);
        while (!condition.test(history())) {
            if (Instant.now().isAfter(deadline)) fail("timed out waiting until " + what);
            Thread.sleep(100);
        }
    }

    /// An `xr ask` message as the worker gets it: a follow-up to turn 1.
    static String followUp(String id, String text) {
        return "<xr-message kind=\"follow-up\" session=\"" + id + "\" turn=\"1\">\n" + text + "\n</xr-message>\n";
    }

    static String msg(Run r) {
        return "exit " + r.exit() + "\nstdout:\n" + r.out() + "\nstderr:\n" + r.err();
    }

    static String verdict(String decision, String findings) {
        return "{\"status\":\"done\",\"summary\":\"reviewed\",\"verdict\":{\"verdict\":\"" + decision + "\",\"summary\":\"" + decision.toLowerCase() + "\",\"findings\":[" + findings + "]}}";
    }

    static final String FINDING = "{\"id\":\"F1\",\"severity\":\"major\",\"claim\":\"the cache never expires\",\"evidence\":\"A.java:1 `class A`\",\"required_change\":\"expire it\"}";

    /// Two fake profiles in one harness with two slots: both review, each gets the other's verdict, both end AGREE.
    Run committee(String secondRound) throws Exception {
        return xr(committeeArgs("review", secondRound, "", "").toArray(String[]::new));
    }

    /// The `xr committee` argv of two fake profiles of `kind` (with `--plan` for a plan); pa reports F1 first, pb agrees first and `bFirst` is extra fields of pb's first turn, `aExtra` an extra turn of pa's script.
    List<String> committeeArgs(String kind, String secondRound, String bFirst, String aExtra) throws IOException {
        Files.writeString(project.resolve("A.java"), "class A {}\n");
        var a = Files.writeString(home.resolve("a.json"), "{\"turns\":[" + turn("sa", "\"final\":" + verdict("REVISE", FINDING)) + ","
                + turn("sa", "\"final\":" + verdict("AGREE", "")) + (aExtra.isEmpty() ? "" : "," + aExtra) + "]}");
        var b = Files.writeString(home.resolve("b.json"), "{\"turns\":[" + turn("sb", bFirst + "\"final\":" + verdict("AGREE", "")) + ","
                + turn("sb", "\"final\":" + secondRound) + "]}");
        var config = Files.createDirectories(home.resolve("config/xr"));
        Files.writeString(config.resolve("slots.properties"), "fake=2\n");
        Files.writeString(config.resolve("profiles.json"), "{\"profiles\": [{\"name\": \"pa\", \"model\": \"fake:" + a + "\", \"thinking\": \"low\", \"kinds\": [\"" + kind + "\"]},"
                + " {\"name\": \"pb\", \"model\": \"fake:" + b + "\", \"thinking\": \"low\", \"kinds\": [\"" + kind + "\"]}]}");
        var args = new ArrayList<>(List.of("committee", "--profiles", "pa,pb", "--project", project.toString(), "--ide", "off"));
        if (kind.equals("plan")) args.addAll(List.of("--plan", Files.writeString(home.resolve("PLAN.md"), "1. do it\n").toString()));
        args.add(brief.toString());
        return args;
    }

    @Test
    void aPlanCommitteeRebutsWithoutDispositionsAndKeepsFindingsUndisposed() throws Exception {
        var r = xr(committeeArgs("plan", verdict("AGREE", ""), "", "").toArray(String[]::new));
        assertEquals(0, r.exit(), msg(r));
        var h = history();
        assertEquals(2, h.reviews().size());
        for (var review : h.reviews().values()) assertEquals(2, review.turns().size());
        assertEquals(0, h.events().stream().filter(x -> x instanceof Event.Dispositions).count(), "a rebuttal disposes of nothing");
    }

    @Test
    void aCommitteeWaitsForItsOwnTurnAndStopsWhenAnotherAskMovedASessionOn() throws Exception {
        var args = committeeArgs("review", verdict("AGREE", ""), "\"delay\":6000,", turn("sa", "\"final\":" + verdict("AGREE", "")));
        var running = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            try {
                return xr(args.toArray(String[]::new));
            } catch (Exception x) {
                throw new RuntimeException(x);
            }
        });
        // pa ends its first turn while pb still runs; another ask starts pa's turn 2 before the committee reads both
        var deadline = Instant.now().plusSeconds(60);
        ReviewId pa = null;
        while (pa == null && Instant.now().isBefore(deadline)) {
            Thread.sleep(100);
            if (!Files.exists(log().file())) continue;
            pa = history().reviews().values().stream().filter(x -> x.title().endsWith("[committee pa]") && x.latest().phase().terminal()).map(Review::id)
                    .findFirst().orElse(null);
        }
        assertNotNull(pa, "pa's first turn ended");
        var ask = xr("ask", pa.value(), "an unrelated follow-up\n\n## Dispositions\nF1: rejected - already covered");
        assertEquals(0, ask.exit(), msg(ask));
        var r = running.get(120, TimeUnit.SECONDS);
        assertEquals(2, r.exit(), msg(r));
        assertTrue(r.err().contains("another ask moved it on"), msg(r));
        assertEquals(1, history().reviews().values().stream().filter(x -> x.title().endsWith("[committee pb]")).findFirst().orElseThrow().turns().size(),
                "no rebuttal launched");
    }

    @Test
    void aCommitteeRebutsOnceAndAgrees() throws Exception {
        var r = committee(verdict("AGREE", ""));
        assertEquals(0, r.exit(), msg(r));
        assertTrue(r.out().contains("== pa (fake:") && r.out().contains("== pb (fake:"), msg(r));
        var h = history();
        assertEquals(2, h.reviews().size());
        for (var review : h.reviews().values()) {
            assertEquals(2, review.turns().size());
            assertTrue(review.title().contains("[committee p"), review.title());
        }
        // pb got pa's finding, pa got pb's empty AGREE
        var pb = h.reviews().values().stream().filter(x -> x.title().endsWith("[committee pb]")).findFirst().orElseThrow();
        var message = Files.readString(pb.runDir().resolve("turn-2-message.md"));
        assertTrue(message.contains("profile pa") && message.contains("the cache never expires"), message);
    }

    @Test
    void aCommitteeWithAFinalReviseExits3() throws Exception {
        var r = committee(verdict("REVISE", FINDING));
        assertEquals(3, r.exit(), msg(r));
    }

    @Test
    void aCommitteeInOneSlotIsRefusedBeforeAnyLaunch() throws Exception {
        committee(verdict("AGREE", ""));
        Files.writeString(home.resolve("config/xr/slots.properties"), "fake=1\n");
        var before = history().reviews().size();
        var r = xr("committee", "--profiles", "pa,pb", "--project", project.toString(), "--ide", "off", brief.toString());
        assertEquals(2, r.exit(), msg(r));
        assertTrue(r.err().contains("has 1 slot(s)"), msg(r));
        assertEquals(before, history().reviews().size());
    }

    @Test
    void questionReplyDone() throws Exception {
        var s = script(turn("s1", "\"final\":" + QUESTION), turn("s1", "\"final\":" + DONE));
        var asked = run(impl(s));
        assertEquals(10, asked.exit(), msg(asked));
        var id = session();
        assertTrue(asked.out().contains("asked 1 question(s)"), msg(asked));
        assertTrue(asked.out().contains("next: xr reply " + id + " Q1=<answer>"), msg(asked));

        // refused before anything is written
        assertEquals(2, xr("reply", id.value(), "Q9=x").exit());
        assertEquals(2, xr("reply", id.value(), "--turn", "2", "Q1=x").exit());
        assertEquals(2, xr("reply", id.value(), "Q1=").exit());
        var ask = xr("ask", id.value(), "hello");
        assertEquals(2, ask.exit());
        assertTrue(ask.err().contains("answer them with xr reply"), msg(ask));
        assertEquals(1, history().find(id).turns().size());

        var answered = xr("reply", id.value(), "--turn", "1", "Q1=b & <c>");
        assertEquals(0, answered.exit(), msg(answered));
        var h = history();
        assertEquals("done", h.find(id).latest().stateKey());
        assertEquals("b & <c>", h.answer(id, TurnNo.FIRST).orElseThrow().answers().getFirst().text());
        var message = Files.readString(h.find(id).runDir().resolve("turn-2-message.md"));
        assertTrue(message.contains("<xr-message kind=\"answer\" session=\"" + id + "\" turn=\"1\">"), message);
        assertTrue(message.contains("<answer id=\"Q1\">b &amp; &lt;c&gt;</answer>"), message);
        assertEquals(2, xr("reply", id.value(), "Q1=again").exit(), "no open question any more");

        // each refused reply is friction of its own kind, about the session; the refused ask is a usage error
        var refused = friction(FrictionKind.REPLY_REFUSED);
        assertEquals(4, refused.size(), refused.toString());
        assertTrue(refused.stream().allMatch(o -> o.session().equals(java.util.Optional.of(id)) && o.harness().equals(java.util.Optional.of("fake"))), refused.toString());
        assertEquals(1, friction(FrictionKind.USAGE_ERROR).size());
    }

    List<Friction.Occurred> friction(FrictionKind kind) throws IOException {
        return FrictionLog.of(log()).read().occurrences().stream().filter(o -> o.kind() == kind).toList();
    }

    @Test
    void planQuestionReplyReviseThenAskNeedsOnlyUndisposedFindings() throws Exception {
        var plan = Files.writeString(home.resolve("PLAN.md"), "1. do it\n");
        var revise = """
                {"status":"done","summary":"two gaps","verdict":{"verdict":"REVISE","summary":"gaps","findings":[\
                {"id":"F1","severity":"major","claim":"c1","evidence":"PLAN.md:1 `do it`","required_change":"r1"},\
                {"id":"F2","severity":"minor","claim":"c2","evidence":"the plan","required_change":"r2"}]}}""";
        var agree = """
                {"status":"done","summary":"fine","verdict":{"verdict":"AGREE","summary":"ok","findings":[]}}""";
        var s = script(turn("s1", "\"final\":" + QUESTION), turn("s1", "\"final\":" + revise), turn("s1", "\"final\":" + QUESTION),
                turn("s1", "\"final\":{\"status\":\"failed\",\"summary\":\"gave up\"}"), turn("s1", "\"final\":" + agree));
        var first = xr("plan", "--model", "fake:" + s, "--thinking", "low", "--project", project.toString(), "--plan", plan.toString(), "--ide", "off",
                brief.toString());
        assertEquals(10, first.exit(), msg(first));
        var id = session().value();
        var revised = xr("reply", id, "Q1=a");
        assertEquals(3, revised.exit(), msg(revised));
        assertTrue(revised.out().contains("F1 major: c1"), msg(revised));
        assertEquals(2, xr("ask", id, "no dispositions").exit(), "a REVISE needs dispositions");
        var dispositions = Files.writeString(home.resolve("d.md"), "## Dispositions\nF1: accepted - fixed\nF2: rejected - covered\n");
        assertEquals(10, xr("ask", id, "@" + dispositions).exit());
        assertEquals(1, xr("reply", id, "Q1=b").exit(), "turn 4 gives up");
        // F1 and F2 were disposed after their verdict: the next ask needs no dispositions
        var last = xr("ask", id, "carry on");
        assertEquals(0, last.exit(), msg(last));
        var h = history();
        assertEquals(List.of("REVISE", "AGREE"), h.verdicts(ReviewId.of(id)).stream().map(Event.Verdict::label).toList());
        assertEquals(1, h.events().stream().filter(e -> e instanceof Event.Dispositions).count());
    }

    @Test
    void reviewVerdictsSetExitAndOpenFindingsNeedDispositions() throws Exception {
        Files.writeString(project.resolve("A.java"), "class A {}\n");
        var s = script(turn("s1", "\"final\":" + verdict("REVISE", FINDING)), turn("s1", "\"final\":" + verdict("AGREE", "")),
                turn("s1", "\"final\":" + verdict("BLOCKED", FINDING)));
        var launched = xr("start", "--detach", "--model", "fake:" + s, "--thinking", "low", "--project", project.toString(), "--ide", "off",
                brief.toString());
        assertEquals(0, launched.exit(), msg(launched));
        var id = session();
        var revised = xr("wait", id.value());
        assertEquals(3, revised.exit(), msg(revised));
        assertTrue(revised.out().contains("next: xr ask " + id + " @<file with ## Dispositions for F1>"), msg(revised));
        var refused = xr("ask", id.value(), "no dispositions");
        assertEquals(2, refused.exit(), msg(refused));
        assertEquals(1, history().find(id).turns().size());
        var dispositions = Files.writeString(home.resolve("review-dispositions.md"), "## Dispositions\nF1: accepted - fixed\n");
        var agreed = xr("ask", id.value(), "@" + dispositions);
        assertEquals(0, agreed.exit(), msg(agreed));
        var blocked = xr("ask", id.value(), "review again");
        assertEquals(4, blocked.exit(), msg(blocked));
        var h = history();
        assertEquals(List.of("REVISE", "AGREE", "BLOCKED"), h.verdicts(id).stream().map(Event.Verdict::label).toList());
        assertEquals(1, h.events().stream().filter(e -> e instanceof Event.Dispositions).count());
    }

    @Test
    void aSupervisorKilledBeforeTheFinalAnswerIsLostAndResumes() throws Exception {
        var s = script(turn("s1", "\"delay\":300,\"die\":\"supervisor-before-final\""), turn("s1", "\"final\":" + DONE));
        var lost = run(impl(s));
        assertEquals(12, lost.exit(), msg(lost));
        var id = session();
        assertEquals("lost", latest().stateKey());
        assertEquals(1, friction(FrictionKind.LOST).size());
        var listed = xr("recover");
        assertTrue(listed.out().contains(id + ":1  lost       xr recover --resume " + id), msg(listed));
        var resumed = xr("recover", "--resume", id.value());
        assertEquals(0, resumed.exit(), msg(resumed));
        var t2 = history().find(id).latest();
        assertEquals(new TurnNo(2), t2.n());
        assertEquals("done", t2.stateKey());
        assertEquals("<xr-message kind=\"notification\" session=\"" + id + "\" turn=\"1\">\nResume working from where you stopped.\n</xr-message>\n",
                Files.readString(history().find(id).runDir().resolve("turn-2-message.md")));
    }

    @Test
    void aSupervisorKilledAfterAZeroHarnessExitIsFinishedAsDone() throws Exception {
        var s = script(turn("s1", "\"final\":" + DONE));
        var lost = run(Map.of("XR_TEST_HALT_AT", "after-harness-exit"), impl(s));
        assertEquals(12, lost.exit(), msg(lost));
        var finished = xr("recover", "--finish", session().value());
        assertEquals(0, finished.exit(), msg(finished));
        var t = latest();
        assertEquals("done", t.stateKey());
        assertTrue(t.end().orElseThrow().recovered());
        assertTrue(t.progress().lost().isPresent());
    }

    @Test
    void aStallExits13WhenWaitingForAttention() throws Exception {
        var s = script(turn("s1", "\"silence\":60000,\"final\":" + DONE));
        var receipt = run(impl(s, "--detach", "--json"));
        assertEquals(0, receipt.exit(), msg(receipt));
        var id = session().value();
        assertTrue(receipt.out().contains("\"next\":\"xr wait " + id + ":1\""), msg(receipt));
        var stalled = xr("wait", id, "--stall", "2s", "--json");
        assertEquals(13, stalled.exit(), msg(stalled));
        assertTrue(stalled.out().contains("\"state\":\"stalled\""), msg(stalled));
        assertEquals(13, xr("wait", id, "--stall", "2s").exit());
        assertEquals(1, friction(FrictionKind.STALLED).size(), "one stall per turn, however often it is seen");
        assertEquals(12, xr("cancel", id).exit());
    }

    @Test
    void maxTimeExits124() throws Exception {
        var s = script(turn("s1", "\"silence\":60000,\"final\":" + DONE));
        var killed = run(impl(s, "--max-time", "2s"));
        assertEquals(124, killed.exit(), msg(killed));
        assertEquals(TurnStatus.TIMEOUT, latest().end().orElseThrow().status());
        var timeout = friction(FrictionKind.TIMEOUT);
        assertEquals(1, timeout.size());
        assertEquals("an impl turn was killed at --max-time 2s", timeout.getFirst().detail());
    }

    @Test
    void anInterruptedFirstTurnWithNoSessionIdCannotResume() throws Exception {
        var s = script(turn(null, "\"delay\":300,\"die\":\"supervisor-before-final\""));
        assertEquals(12, run(impl(s)).exit());
        var refused = xr("recover", "--resume", session().value());
        assertEquals(2, refused.exit(), msg(refused));
        assertTrue(refused.err().contains("relaunch the brief as a new session"), msg(refused));
        assertTrue(refused.err().contains("turn-1-message.md"), msg(refused));
    }

    @Test
    void aLauncherKilledAfterTheLaunchLineLeavesALostTurnThatRecoverRelaunches() throws Exception {
        var s = script(turn("s1", "\"final\":" + DONE), turn("s2", "\"final\":" + DONE));
        var halted = run(Map.of("XR_TEST_HALT_AT", "after-launch"), impl(s));
        assertEquals(137, halted.exit(), msg(halted));
        var id = session().value();
        assertEquals("launched", latest().stateKey());
        assertEquals(12, xr("wait", id).exit(), "no unit: lost");
        var byHand = xr("run-turn", id, "1");
        assertEquals(2, byHand.exit(), msg(byHand));
        assertTrue(latest().progress().start().isEmpty(), "run-turn ran nothing");
        var resumed = xr("recover", "--resume", id);
        assertEquals(0, resumed.exit(), msg(resumed));
        var r = history().find(ReviewId.of(id));
        assertEquals(new TurnNo(2), r.latest().n());
        assertEquals("done", r.latest().stateKey());
        assertEquals(Files.readString(r.runDir().resolve("turn-1-message.md")), Files.readString(r.runDir().resolve("turn-2-message.md")));
    }

    @Test
    void leftoversOfALauncherKilledBeforeTheLaunchLineAreReplaced() throws Exception {
        var s = script(turn("s1", "\"final\":" + DONE), turn("s1", "\"final\":" + DONE));
        assertEquals(0, run(impl(s)).exit());
        var id = session().value();
        var run = history().find(ReviewId.of(id)).runDir();
        assertEquals(137, xr(Map.of("XR_TEST_HALT_AT", "after-spec"), "ask", id, "first").exit());
        assertTrue(Files.exists(run.resolve("turn-2-spec.json")));
        assertEquals(137, xr(Map.of("XR_TEST_HALT_AT", "after-message"), "ask", id, "second").exit());
        assertEquals(followUp(id, "second"), Files.readString(run.resolve("turn-2-message.md")));
        assertEquals(1, history().find(ReviewId.of(id)).turns().size(), "no launch yet");
        var third = xr("ask", id, "third");
        assertEquals(0, third.exit(), msg(third));
        var t2 = history().find(ReviewId.of(id)).latest();
        assertEquals(new TurnNo(2), t2.n(), "the retry reuses the turn number");
        assertEquals(followUp(id, "third"), Files.readString(run.resolve("turn-2-message.md")));
        assertEquals(Chore.sha256(Files.readAllBytes(run.resolve("turn-2-spec.json"))), t2.launch().orElseThrow().specSha256());
    }

    @Test
    void aRetryWithAKnownIdemKeyGetsItsReceiptBeforeAnyPreflight() throws Exception {
        var s = script(turn("s1", "\"final\":" + DONE), turn("s1", "\"final\":" + DONE), turn("s1", "\"final\":" + DONE));
        var first = run(impl(s, "--idem", "k1"));
        assertEquals(0, first.exit(), msg(first));
        var id = session().value();
        // without XR_FAKE_HARNESS=1 the model check refuses the fake harness, standing in for a preflight that fails on the retry
        var retried = run(Map.of("XR_FAKE_HARNESS", "0"), impl(s, "--idem", "k1"));
        assertEquals(0, retried.exit(), msg(retried));
        assertTrue(retried.err().contains("(an earlier launch with this --idem key)"), msg(retried));
        assertEquals(0, xr("ask", id, "more", "--thinking", "low", "--idem", "k2").exit());
        var askAgain = xr(Map.of("XR_FAKE_HARNESS", "0"), "ask", id, "more", "--thinking", "low", "--idem", "k2");
        assertEquals(0, askAgain.exit(), msg(askAgain));
        assertTrue(askAgain.err().contains(id + " turn 2 done (an earlier launch with this --idem key)"), msg(askAgain));
        assertEquals(2, history().find(ReviewId.of(id)).turns().size(), "no launch from a retry");
        // a directory that --add-dir named on the first launch is gone by the retry
        var extra = Files.createDirectories(home.resolve("extra"));
        assertEquals(0, xr("ask", id, "with a dir", "--add-dir", extra.toString(), "--idem", "k4").exit());
        Files.delete(extra);
        var dirGone = xr("ask", id, "with a dir", "--add-dir", extra.toString(), "--idem", "k4");
        assertEquals(0, dirGone.exit(), msg(dirGone));
        assertTrue(dirGone.err().contains(id + " turn 3 done (an earlier launch with this --idem key)"), msg(dirGone));
        var fresh = run(Map.of("XR_FAKE_HARNESS", "0"), impl(s, "--idem", "k3"));
        assertEquals(2, fresh.exit(), "a new key goes through the checks: " + msg(fresh));
    }

    @Test
    void aMissingBriefIsAUsageError() throws Exception {
        var args = impl(script(turn("s1", "\"final\":" + DONE)));
        args.set(args.size() - 1, home.resolve("missing.md").toString());
        var r = run(args);
        assertEquals(2, r.exit(), msg(r));
        assertTrue(r.err().contains("no such file: " + home.resolve("missing.md")), msg(r));
    }

    @Test
    void aDoneEnvelopeWithANonZeroExitFailsAndRecoverFinishAgrees() throws Exception {
        var s = script(turn("s1", "\"final\":" + DONE + ",\"exit\":3"));
        var failed = run(impl(s));
        assertEquals(1, failed.exit(), msg(failed));
        assertEquals(TurnStatus.FAILED, latest().end().orElseThrow().status());
        assertEquals(3, latest().end().orElseThrow().exit());

        var lost = run(Map.of("XR_TEST_HALT_AT", "before-end"), impl(s));
        assertEquals(12, lost.exit(), msg(lost));
        assertTrue(latest().progress().harnessExit().isPresent());
        var finished = xr("recover", "--finish", session().value());
        assertEquals(1, finished.exit(), msg(finished));
        assertEquals(TurnStatus.FAILED, latest().end().orElseThrow().status());
    }

    @Test
    void recoverFinishRefusesATurnWithNoHarnessExit() throws Exception {
        var s = script(turn("s1", "\"final\":" + DONE + ",\"die\":\"supervisor-after-final\""));
        assertEquals(12, run(impl(s)).exit());
        var refused = xr("recover", "--finish", session().value());
        assertEquals(2, refused.exit(), msg(refused));
        assertTrue(refused.err().contains("has no harness-exit"), msg(refused));
    }

    @Test
    void cancelStopsTheTurnAndFreesItsSlot() throws Exception {
        var s = script(turn("s1", "\"silence\":60000,\"final\":" + DONE));
        assertEquals(0, run(impl(s, "--detach")).exit());
        var id = session();
        until("the turn started", h -> h.find(id).latest().progress().start().isPresent());
        var refused = run(impl(s, "--detach"));
        assertEquals(2, refused.exit(), "the slot is taken");
        var cancelled = xr("cancel", id.value());
        assertEquals(12, cancelled.exit(), msg(cancelled));
        assertEquals("cancelled", history().find(id).latest().stateKey());
        assertEquals(2, xr("cancel", id.value()).exit(), "already terminal");
        var next = run(impl(s, "--detach"));
        assertEquals(0, next.exit(), msg(next));
        assertEquals(12, xr("cancel", session().value()).exit());
    }

    @Test
    void aCancelRacingANormalEndLeavesTheEnd() throws Exception {
        var s = script(turn("s1", "\"delay\":1500,\"final\":" + DONE));
        assertEquals(0, run(impl(s, "--detach")).exit());
        var id = session();
        until("the turn started", h -> h.find(id).latest().progress().start().isPresent());
        // the cancel is recorded, but the stop never reaches the unit before the supervisor's end
        log().transaction(tx -> {
            tx.append(new Event.Cancel(id, TurnNo.FIRST, Instant.now()));
            return null;
        });
        assertEquals(0, xr("wait", id.value(), "--for", "end").exit());
        var t = history().find(id).latest();
        assertEquals("done", t.stateKey());
        assertTrue(t.progress().cancel().isPresent());
    }

    /// A chore in the fake harness whose acceptance command is `acceptance`, in a fresh git repository.
    List<String> chore(Path script, String acceptance, String... more) throws Exception {
        for (var cmd : List.of(List.of("git", "init", "-q"), List.of("git", "-c", "user.email=t@t", "-c", "user.name=t", "commit", "-q", "--allow-empty", "-m", "base"))) {
            assertEquals(0, new ProcessBuilder(cmd).directory(project.toFile()).inheritIO().start().waitFor());
        }
        Files.writeString(brief, "# a chore\n\n## Files\n\n- out.txt\n\n## Acceptance\n\n```sh\n" + acceptance + "\n```\n");
        var args = new ArrayList<>(List.of("chore", "--model", "fake:" + script, "--project", project.toString()));
        args.addAll(List.of(more));
        args.add(brief.toString());
        return args;
    }

    @Test
    void aCancelDuringPostProcessingKeepsTheHarnessExit() throws Exception {
        var s = script(turn("s1", "\"write\":{\"out.txt\":\"x\"},\"final\":" + DONE));
        assertEquals(0, run(chore(s, "sleep 30", "--detach")).exit());
        var id = session();
        until("the harness exited", h -> h.find(id).latest().progress().harnessExit().isPresent());
        var cancelled = xr("cancel", id.value());
        assertEquals(12, cancelled.exit(), msg(cancelled));
        var t = history().find(id).latest();
        assertEquals("cancelled", t.stateKey());
        assertTrue(t.progress().harnessExit().isPresent());
    }

    @Test
    void aCancelRecordedBeforeTheHarnessExitKeepsBothAndCannotBeFinished() throws Exception {
        var s = script(turn("s1", "\"delay\":2000,\"final\":" + DONE));
        assertEquals(0, run(Map.of("XR_TEST_HALT_AT", "before-end"), impl(s, "--detach")).exit());
        var id = session();
        until("the turn started", h -> h.find(id).latest().progress().start().isPresent());
        log().transaction(tx -> {
            tx.append(new Event.Cancel(id, TurnNo.FIRST, Instant.now()));
            return null;
        });
        assertEquals(12, xr("wait", id.value()).exit());
        var h = history();
        var t = h.find(id).latest();
        assertEquals("cancelled", t.stateKey());
        var order = h.events().stream().filter(e -> e.id().equals(id) && (e instanceof Event.Cancel || e instanceof Event.HarnessExit))
                .map(e -> e.getClass().getSimpleName()).toList();
        assertEquals(List.of("Cancel", "HarnessExit"), order);
        var refused = xr("recover", "--finish", id.value());
        assertEquals(2, refused.exit(), msg(refused));
        assertTrue(refused.err().contains("was cancelled"), msg(refused));
    }

    @Test
    void aChoreEndingAtItsTimeLimitStillGetsItsVerdictAfterALongAcceptance() throws Exception {
        var s = script(turn("s1", "\"delay\":2000,\"write\":{\"out.txt\":\"x\"},\"final\":" + DONE));
        // the acceptance command outlasts the scaled 1 s parsing margin; it has its own budget
        var done = run(Map.of("XR_PARSE_BUDGET_S", "1", "XR_ACCEPTANCE_TIMEOUT_S", "20"), chore(s, "sleep 3 && test -f out.txt", "--max-time", "3s"));
        assertEquals(0, done.exit(), msg(done));
        assertTrue(done.out().contains("verify: PASSED"), msg(done));
        assertEquals(TurnStatus.DONE, latest().end().orElseThrow().status());
    }

    @Test
    void dryRunPrintsBothCommandsAndStartsNothing() throws Exception {
        var s = script(turn("s1", "\"final\":" + DONE));
        var dry = run(Map.of("XR_DRY_RUN", "1"), impl(s));
        assertEquals(0, dry.exit(), msg(dry));
        assertTrue(dry.out().startsWith("systemd-run: --user --unit=" + unitPrefix + "-"), msg(dry));
        assertTrue(dry.out().contains("argv: xr.harness.FakeWorker"), msg(dry));
        assertFalse(Files.exists(home.resolve("state/xr/reviews.jsonl")) && !history().events().isEmpty());
    }
    @Test
    void ownedQuestionAndTransferFenceEveryContinuation() throws Exception {
        var s = script(turn("s1", "\"final\":" + QUESTION), turn("s1", "\"final\":" + DONE), turn("s1", "\"final\":" + DONE));
        assertEquals(10, run(Map.of("XR_OWNER", "parent"), impl(s)).exit());
        var id = session().value();
        var parent = Map.of("XR_OWNER", "parent", "XR_GENERATION", "1");
        var successor = Map.of("XR_OWNER", "successor", "XR_GENERATION", "2");
        assertEquals(2, xr("reply", id, "Q1=x").exit());
        assertEquals(0, xr("transfer", "prepare", id, "--transfer", "t", "--owner", "parent", "--generation", "1", "--to", "successor").exit());
        assertEquals(2, xr(parent, "reply", id, "Q1=x").exit());
        assertEquals(0, xr("transfer", "finalize", id, "--transfer", "t", "--owner", "parent", "--generation", "1", "--to", "successor").exit());
        assertEquals(2, xr(successor, "reply", id, "Q1=x").exit());
        assertEquals(0, xr("transfer", "release", id, "--transfer", "t", "--owner", "parent", "--generation", "1", "--to", "successor").exit());
        assertEquals(2, xr(parent, "reply", id, "Q1=x").exit());
        assertEquals(0, xr(successor, "reply", id, "Q1=x").exit());
        assertEquals(2, xr(parent, "ask", id, "continue").exit());
        assertEquals(0, xr(successor, "ask", id, "continue").exit());
    }

    @Test
    void ownedCancelAndRecoveryRequireTheCurrentGeneration() throws Exception {
        var s = script(turn("s1", "\"silence\":60000,\"final\":" + DONE), turn("s1", "\"final\":" + DONE));
        assertEquals(0, run(Map.of("XR_OWNER", "parent"), impl(s, "--detach")).exit());
        var id = session().value();
        until("the turn started", h -> h.find(java.util.Optional.of(id)).latest().progress().start().isPresent());
        assertEquals(2, xr("cancel", id).exit());
        assertEquals(12, xr(Map.of("XR_OWNER", "parent", "XR_GENERATION", "1"), "cancel", id).exit());
        assertEquals(2, xr("recover", "--resume", id).exit());
        assertEquals(0, xr(Map.of("XR_OWNER", "parent", "XR_GENERATION", "1"), "recover", "--resume", id).exit());
    }

    @Test
    void ownedRecoverFinishIsFenced() throws Exception {
        var s = script(turn("s1", "\"final\":" + DONE));
        assertEquals(12, run(Map.of("XR_OWNER", "parent", "XR_TEST_HALT_AT", "after-harness-exit"), impl(s)).exit());
        var id = session().value();
        assertEquals(2, xr("recover", "--finish", id).exit());
        assertEquals(0, xr("transfer", "prepare", id, "--transfer", "finish", "--owner", "parent", "--generation", "1", "--to", "next").exit());
        assertEquals(2, xr(Map.of("XR_OWNER", "parent", "XR_GENERATION", "1"), "recover", "--finish", id).exit());
        assertEquals(0, xr("transfer", "abort", id, "--transfer", "finish", "--owner", "parent", "--generation", "1", "--to", "next").exit());
        assertEquals(0, xr(Map.of("XR_OWNER", "parent", "XR_GENERATION", "1"), "recover", "--finish", id).exit());
    }

}
