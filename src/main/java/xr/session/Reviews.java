package xr.session;

import xr.state.Event;
import xr.state.History;
import xr.state.StateLog;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

import static xr.cli.Env.HOME;

/// The state directory and its event log.
public final class Reviews {
    private Reviews() {}

    public static final Path STATE = stateHome().resolve("xr");

    /// `${XDG_CONFIG_HOME:-~/.config}/xr`, where `slots.properties` lives.
    public static final Path CONFIG = configHome().resolve("xr");

    public static final StateLog LOG = StateLog.in(STATE);

    public static void append(Event event) throws IOException {
        LOG.append(event);
    }

    /// The whole log, read once per call.
    public static History history() throws IOException {
        return LOG.read();
    }

    public static Map<xr.state.ReviewId, Review> all() throws IOException {
        return history().reviews();
    }

    /// The session `id`, or the most recent one when it is null or `last`.
    public static Review find(String id) throws IOException {
        return history().find(Optional.ofNullable(id));
    }

    static Path configHome() {
        var xdg = System.getenv("XDG_CONFIG_HOME");
        return xdg == null || xdg.isEmpty() ? HOME.resolve(".config") : Path.of(xdg);
    }

    /// `$XDG_STATE_HOME`, or `~/.local/state` when it is unset or empty.
    static Path stateHome() {
        var xdg = System.getenv("XDG_STATE_HOME");
        return xdg == null || xdg.isEmpty() ? HOME.resolve(".local/state") : Path.of(xdg);
    }
}
