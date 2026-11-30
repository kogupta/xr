package xr.harness;

import xr.cli.UserError;
import xr.ide.Ide;
import xr.model.Effort;
import xr.model.Model;
import xr.model.ModelCache;
import xr.model.ModelCatalog;
import xr.session.TurnSpec;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

/// A harness for agent sessions: it lists models with their thinking levels and runs a turn with IDE tools or without them.
public sealed interface SessionHarness extends Harness permits Omp, Codex, Claude, Zcode, Agy, Fake, CcSubagent {
    /// argv for one turn
    List<String> command(TurnSpec.Agent turn) throws IOException;

    /// the models this harness runs, with the thinking levels each accepts
    ModelCatalog catalog() throws IOException, InterruptedException;

    /// The model a launch asks for, checked against [#catalog]. A miss on a cached catalog reloads it once, so a model released since the last refresh resolves.
    default Model resolve(String model, Effort thinking) throws IOException, InterruptedException {
        try {
            return catalog().resolve(model, thinking);
        } catch (UserError miss) {
            if (!ModelCache.expire(name())) throw miss;
            return catalog().resolve(model, thinking);
        }
    }

    /// Why this harness cannot run a session in this IDE mode; empty when it can. [xr.session.Kind.Agent] checks it, so a session kind with an unsupported mode cannot be built.
    default Optional<String> refuses(Ide mode) {
        return Optional.empty();
    }

    /// The session harness for a `--model` prefix or a `--harness` value.
    static SessionHarness named(String name) {
        if (Harness.named(name) instanceof SessionHarness h) return h;
        throw new UserError(name + " does not run agent sessions; use omp, codex, claude, zcode or agy (impl only)");
    }
}
