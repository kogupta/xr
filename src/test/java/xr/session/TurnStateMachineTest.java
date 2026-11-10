package xr.session;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;
import xr.state.Event;
import xr.state.EventCodec;
import xr.state.History;
import xr.state.ReviewId;
import xr.state.SessionId;
import xr.state.TurnNo;
import xr.state.TurnStatus;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/// The turn state machine of a launched turn: every transition the plan allows is accepted, every other one skipped.
class TurnStateMachineTest {
    static final ReviewId ID = ReviewId.of("r1");
    static final TurnNo N = TurnNo.FIRST;
    static final Instant T = Instant.parse("2026-11-10T00:00:00Z");

    static Event event(String name) {
        return switch (name) {
            case "start" -> new Event.Started(ID, N, T, 1, "inv", Path.of("/l"));
            case "harness-exit" -> new Event.HarnessExit(ID, N, T, 0, false);
            case "cancel" -> new Event.Cancel(ID, N, T);
            case "end" -> new Event.End(ID, N, T, 0, Optional.empty(), Optional.of(TurnStatus.DONE), Optional.empty(), false);
            case "recovered-end" -> new Event.End(ID, N, T, 0, Optional.empty(), Optional.of(TurnStatus.DONE), Optional.empty(), true);
            case "lost" -> new Event.Lost(ID, N, T, Optional.empty(), Optional.empty());
            default -> throw new IllegalArgumentException(name);
        };
    }

    /// The progress after `history` (space-separated events after the launch), or empty when one of them is refused.
    static Optional<Turn.Progress> after(String history) {
        Optional<Turn.Progress> p = Optional.of(Turn.Progress.NONE);
        for (var e : history.isBlank() ? List.<String>of() : List.of(history.split(" "))) p = p.flatMap(x -> x.accept(event(e)));
        return p;
    }

    @ParameterizedTest(name = "launch {0} then {1}: {2}")
    @CsvSource(delimiter = '|', value = {
            // launch then start, cancel, end or lost
            "'' | start | true", "'' | cancel | true", "'' | end | true", "'' | lost | true", "'' | harness-exit | false", "'' | recovered-end | false",
            // start then harness-exit, cancel, end or lost
            "start | harness-exit | true", "start | cancel | true", "start | end | true", "start | lost | true", "start | start | false",
            // harness-exit then cancel, end or lost
            "start harness-exit | cancel | true", "start harness-exit | end | true", "start harness-exit | lost | true",
            "start harness-exit | harness-exit | false", "start harness-exit | start | false",
            // cancel then harness-exit (after a start), end or lost; once only
            "start cancel | harness-exit | true", "cancel | harness-exit | false", "cancel | start | false", "cancel | end | true", "cancel | lost | true",
            "start cancel | cancel | false", "start cancel harness-exit | end | true", "start harness-exit cancel | lost | true",
            // terminal: nothing after end; after lost only the recovered end of a turn with a harness-exit and no cancel
            "start end | lost | false", "start end | cancel | false", "start end | end | false", "start end | harness-exit | false",
            "start lost | end | false", "start lost | recovered-end | false", "start harness-exit lost | recovered-end | true",
            "start harness-exit lost | end | false", "start harness-exit cancel lost | recovered-end | false", "start lost | lost | false",
            "start lost | cancel | false", "start harness-exit lost recovered-end | recovered-end | false",
    })
    void transitions(String before, String next, boolean accepted) {
        var p = after(before).orElseThrow(() -> new AssertionError("the history '" + before + "' itself is refused"));
        assertEquals(accepted, p.accept(event(next)).isPresent());
    }

    @Test
    void phases() {
        var turn = new Turn(N, T, new Turn.Origin.Unit(launch()), Path.of("/l"), Optional.empty(), Turn.Progress.NONE);
        assertEquals(Turn.Phase.LAUNCHED, turn.with(after("").orElseThrow()).phase());
        assertEquals(Turn.Phase.RUNNING, turn.with(after("start harness-exit").orElseThrow()).phase());
        assertEquals(Turn.Phase.CANCELLING, turn.with(after("start cancel").orElseThrow()).phase());
        assertEquals(Turn.Phase.CANCELLED, turn.with(after("start cancel lost").orElseThrow()).phase());
        assertEquals(Turn.Phase.ENDED, turn.with(after("start cancel end").orElseThrow()).phase(), "an end that came first wins over the cancel");
        assertEquals(Turn.Phase.LOST, turn.with(after("start lost").orElseThrow()).phase());
        assertEquals(Turn.Phase.ENDED, turn.with(after("start harness-exit lost recovered-end").orElseThrow()).phase());
    }

    static Event.Launch launch() {
        return new Event.Launch(ID, N, T, "xr-r1-t1.service", Path.of("/r/turn-1-spec.json"), "0".repeat(64), Optional.empty(), Optional.empty(),
                new Event.TurnSettings.Chore(), List.of(), Optional.of(new Event.Opening(new Kind.Chore(), "m", Path.of("/p"), "t", Path.of("/r"))),
                Optional.empty());
    }

    @Test
    void theLogSkipsTransitionsThatDoNotFitAndWarns() {
        var lines = new ArrayList<String>();
        lines.add(EventCodec.render(launch()));
        lines.add(EventCodec.render(event("harness-exit"))); // before any start: skipped
        lines.add(EventCodec.render(event("start")));
        lines.add(EventCodec.render(event("lost")));
        lines.add(EventCodec.render(event("end"))); // an ordinary end after lost: skipped
        lines.add(EventCodec.render(new Event.Started(ID, new TurnNo(2), T, 1, "inv", Path.of("/l")))); // a turn it does not have
        var h = History.read(lines);
        assertEquals(List.of(2, 5, 6), h.skipped().stream().map(History.Skipped::line).toList(), h.skipped().toString());
        assertEquals("lost", h.find(ID).latest().stateKey());
        assertTrue(h.skipped().get(1).reason().contains("which is lost"), h.skipped().get(1).reason());
    }

    @Test
    void newEventsRoundTrip() {
        var events = List.<Event>of(launch(), event("start"), event("harness-exit"), event("cancel"), event("lost"), event("recovered-end"),
                new Event.End(ID, N, T, 0, Optional.of(new SessionId("s")), Optional.of(TurnStatus.QUESTION), Optional.of(Path.of("/r/turn-1-envelope.json")), false),
                new Event.Answer(ID, N, T, List.of(new Event.AnswerItem(new xr.envelope.Envelope.QuestionId("Q1"), "yes")),
                        Optional.of(new Event.Idem("k", "a".repeat(64)))),
                new Event.BreakerReset(ID, T),
                new Event.Lost(ID, N, T, Optional.of("signal"), Optional.of(9)));
        for (var e : events) assertEquals(e, EventCodec.parse(EventCodec.render(e)), EventCodec.render(e));
        // a legacy end has no status and reads as done or failed by its exit code
        assertEquals(TurnStatus.DONE, ((Event.End) EventCodec.parse("{\"ev\":\"end\",\"id\":\"r1\",\"turn\":1,\"ts\":\"2026-11-10T00:00:00Z\",\"exit\":0}")).status());
        assertEquals(TurnStatus.FAILED, ((Event.End) EventCodec.parse("{\"ev\":\"end\",\"id\":\"r1\",\"turn\":1,\"ts\":\"2026-11-10T00:00:00Z\",\"exit\":124}")).status());
    }
}
