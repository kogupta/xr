package xr.harness;

import xr.cli.Env;
import xr.cli.UserError;
import xr.ide.Ide;
import xr.json.Json;
import xr.model.Effort;
import xr.model.Model;
import xr.model.ModelCatalog;
import xr.model.ModelCache;
import xr.session.TurnResult;
import xr.session.TurnSpec;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static xr.process.Processes.exec;

/// The OSS-built ZCode runtime (zcode.cjs) under plain node, driven the way
/// zcode-cli drives it: `--prompt <msg> --json [--resume <sess>]`, the nudge
/// leading the first prompt as it does for codex. Model and thinking level
/// have no CLI flags: they ride a per-run snapshot of the personal provider
/// config (defaultModelSelection), the same mechanism `zcode-cli send --model`
/// uses. The runtime shares its credential and session store with the ZCode
/// desktop app; auth happens there. No IDE facade wiring yet: `--ide require`
/// and `strict` are usage errors, `auto` runs without IDE tools.
public record Zcode() implements SessionHarness {
    static final List<Effort> LEVELS = List.of(Effort.LOW, Effort.MEDIUM, Effort.HIGH);

    public String name() {
        return "zcode";
    }

    /// `zcode-cli models` prints the account's catalog as JSON; the builtin config does not
    /// carry per-model reasoning levels, so models without an effortLevels list take the
    /// common low/medium/high.
    public ModelCatalog catalog() throws IOException, InterruptedException {
        return new ModelCatalog(ModelCache.models("zcode", Zcode::liveModels));
    }

    static List<Model> liveModels() throws IOException, InterruptedException {
        var out = exec(List.of("zcode-cli", "models"));
        if (!(Json.tryParse(out).orElse(null) instanceof Json.Obj root)
                || !(root.get("models") instanceof Json.Arr(List<Json> list))) {
            throw new UserError("`zcode-cli models` printed no model list; run `zcode-cli doctor`");
        }
        var models = new ArrayList<Model>();
        for (var item : list) {
            if (!(item instanceof Json.Obj m) || m.str("providerId") == null || m.str("modelId") == null) continue;
            var levels = new ArrayList<Effort>();
            if (m.get("effortLevels") instanceof Json.Arr(List<Json> items)) {
                for (var level : items) {
                    if (level instanceof Json.Str s) Effort.of(s.value()).ifPresent(levels::add);
                }
            }
            if (levels.isEmpty()) levels.addAll(LEVELS);
            models.add(new Model(m.str("providerId") + "/" + m.str("modelId"), List.copyOf(levels)));
        }
        return List.copyOf(models);
    }

    public List<String> command(TurnSpec.Agent turn) throws IOException {
        var review = turn.review();
        var runDir = turn.runDir();
        writeModelSnapshot(runDir, review.model(), turn.thinking());
        var prompt = review.session().isEmpty()
                ? Files.readString(runDir.resolve("nudge.md")) + "\n---\n\n" + turn.message()
                : turn.message();
        var cmd = new ArrayList<>(List.of(node(), runtime().toString(), "--prompt", prompt, "--json"));
        // No pattern-level tool permissions: a review loses Edit and Write (Bash stays for
        // read-only git, the nudge forbids the rest), an impl keeps everything, so
        // `--access full` changes only the nudge.
        if (!turn.kind().edits()) {
            cmd.addAll(List.of("--disallowed-tools", "Edit,Write"));
        }
        review.session().ifPresent(s -> cmd.addAll(List.of("--resume", s.value())));
        if (!review.addDirs().isEmpty()) {
            System.err.println("xr: zcode has no --add-dir flag; the session may not read outside " + review.project());
        }
        return cmd;
    }

    /// The runtime's headless mode has no facade wiring yet (its MCP config source is unverified); require and strict would promise tools the session cannot have.
    public Optional<String> refuses(Ide mode) {
        return mode == Ide.REQUIRE || mode == Ide.STRICT
                ? Optional.of("--ide " + mode.key() + ": the zcode harness has no IDE facade wiring yet; use --ide auto or off") : Optional.empty();
    }

    public void env(Map<String, String> env, Ide.Nav nav) {
        // The 3-arg override below carries the per-run config; this one is never called for zcode.
    }

    /// The runtime reads its provider catalog and model selection from these; the personal
    /// config is the run's snapshot, so concurrent zcode sessions never race on model choice.
    @Override
    public void env(Map<String, String> env, Ide.Nav nav, TurnSpec turn) {
        env.put("ZCODE_BUILTIN_PROVIDER_CONFIG_FILE", builtinConfig());
        env.put("ZCODE_PERSONAL_PROVIDER_CONFIG_FILE",
                turn.runDir().resolve("personal-provider-config.json").toString());
    }

    /// The turn's stdout is one final JSON object (sessionId, response, projection); an error
    /// object carries the failure instead. The `--json` format is still stabilizing upstream,
    /// so a whole-file parse miss falls back to scanning line-start `{` segments and keeping
    /// the last object that parses — the same tolerance zcode-cli's log classifier has.
    /// Tool-call events are not part of the output yet.
    public TurnResult parse(Path runDir, int n) throws IOException {
        var log = runDir.resolve("turn-" + n + ".jsonl");
        if (!Files.exists(log)) return new TurnResult(Optional.empty(), "", List.of());
        var text = Files.readString(log);
        Json.Obj root = null;
        if (Json.tryParse(text).orElse(null) instanceof Json.Obj whole) {
            root = whole;
        } else {
            var lines = text.split("\n", -1);
            for (int i = 0; i < lines.length; i++) {
                if (!lines[i].startsWith("{")) continue;
                var candidate = new StringBuilder();
                for (int j = i; j < lines.length; j++) {
                    candidate.append(lines[j]).append('\n');
                    // Only a result-bearing object replaces an earlier one, so a trailing
                    // non-result object cannot drop the sessionId — the same field-wise
                    // meaning the Go classifier gives to "last conclusive value".
                    if (Json.tryParse(candidate.toString()).orElse(null) instanceof Json.Obj o && isResult(o)) {
                        root = o;
                        i = j;
                        break;
                    }
                }
            }
        }
        if (root == null) return new TurnResult(Optional.empty(), "", List.of());
        String session = root.str("sessionId");
        if (session == null && root.get("result") instanceof Json.Obj r) session = r.str("sessionId");
        var response = Optional.ofNullable(root.str("response")).orElse("");
        if (response.isBlank() && root.get("error") instanceof Json.Obj e) {
            response = "error: " + Optional.ofNullable(e.str("message")).orElse("(no message)");
        }
        return new TurnResult(Optional.ofNullable(session), response, List.of(), Optional.empty(), true);
    }

    /// zcode writes one final object: its response is the whole digest.
    @Override
    public List<String> digest(Path runDir, int n) throws IOException {
        var text = parse(runDir, n).finalText();
        return text.isBlank() ? List.of() : List.of(xr.session.EventLog.say(text));
    }

    /// Fails fast when the runtime is missing or renamed the flags xr depends on, instead of
    /// wasting a model turn. Mirrors [Omp#checkOmpFlags].
    public static void checkZcodeFlags() throws IOException, InterruptedException {
        var runtime = runtime();
        if (!Files.isRegularFile(runtime)) {
            throw new UserError("no zcode runtime at " + runtime
                    + "; copy it there or set ZCODE_CLI_RUNTIME (see the zcode-cli README)");
        }
        var help = exec(List.of(node(), runtime.toString(), "--help"));
        for (var flag : List.of("--prompt", "--resume", "--json", "--disallowed-tools")) {
            if (!help.contains(flag)) {
                throw new UserError("zcode --help no longer lists " + flag + "; update Zcode.java");
            }
        }
    }

    static Path runtime() {
        var override = System.getenv("ZCODE_CLI_RUNTIME");
        if (override != null && !override.isBlank()) return Path.of(override);
        return Env.HOME.resolve(".zcode-cli/runtime/zcode.cjs");
    }

    static String node() {
        var override = System.getenv("ZCODE_CLI_NODE");
        if (override != null && !override.isBlank()) return override;
        return "node";
    }

    /// Whether an object carries any field the turn result is read from.
    static boolean isResult(Json.Obj o) {
        return o.get("sessionId") != null || o.get("response") != null || o.get("projection") != null
                || o.get("error") != null || o.get("result") != null;
    }

    /// The shared personal config, honoring the same ZCODE_CLI_* overrides zcode-cli's
    /// DetectPaths takes.
    static Path personalConfigBase() {
        var explicit = System.getenv("ZCODE_CLI_PERSONAL_CONFIG");
        if (explicit != null && !explicit.isBlank()) return Path.of(explicit);
        var home = System.getenv("ZCODE_CLI_HOME");
        var root = home != null && !home.isBlank() ? Path.of(home) : Env.HOME.resolve(".zcode-cli");
        return root.resolve("runtime/personal-provider-config.json");
    }

    static String builtinConfig() {
        var override = System.getenv("ZCODE_CLI_BUILTIN_CONFIG");
        if (override != null && !override.isBlank()) return override;
        var mac = Env.HOME.resolve("Applications/ZCode.app/Contents/Resources/config/provider/zcode-builtin.json");
        if (Files.isRegularFile(mac)) return mac.toString();
        var linux = Path.of("/opt/ZCode/resources/config/provider/zcode-builtin.json");
        if (Files.isRegularFile(linux)) return linux.toString();
        throw new UserError("no builtin provider config (tried " + mac + " and " + linux
                + "); set ZCODE_CLI_BUILTIN_CONFIG — zcode-cli doctor lists its paths");
    }

    /// A copy of the shared personal provider config with defaultModelSelection set to this
    /// session's model and reasoning level, in the entry shape zcode-cli's WriteDefault uses.
    /// Rewritten every turn: whether the runtime re-reads defaultModelSelection on a `--resume`
    /// turn is unverified, so a `--thinking` change on `xr ask` may not take effect mid-session.
    static void writeModelSnapshot(Path runDir, String model, Effort thinking) throws IOException {
        var slash = model.indexOf('/');
        if (slash < 1) throw new UserError("zcode model id must be provider/model, got '" + model + "'");
        Map<String, Json> rootFields;
        var base = personalConfigBase();
        if (Files.isRegularFile(base)
                && Json.tryParse(Files.readString(base)).orElse(null) instanceof Json.Obj baseRoot
                && baseRoot.get("config") instanceof Json.Obj) {
            rootFields = new LinkedHashMap<>(baseRoot.fields());
        } else {
            rootFields = new LinkedHashMap<>(Map.of(
                    "schemaVersion", new Json.Num(1),
                    "config", new Json.Obj(Map.of(
                            "providerConfigRules", new Json.Obj(Map.of("providerRules", new Json.Arr(List.of()))),
                            "modelConfigRules", new Json.Obj(Map.of(
                                    "providerModelRules", new Json.Arr(List.of()),
                                    "manualProviderModelRules", new Json.Arr(List.of())))))));
        }
        var config = new LinkedHashMap<>(((Json.Obj) rootFields.get("config")).fields());
        var entry = new LinkedHashMap<String, Json>();
        entry.put("providerId", new Json.Str(model.substring(0, slash)));
        entry.put("modelId", new Json.Str(model.substring(slash + 1)));
        entry.put("options", new Json.Obj(Map.of("reasoningLevel", new Json.Str(thinking.key()))));
        config.put("defaultModelSelection", new Json.Obj(entry));
        rootFields.put("config", new Json.Obj(config));
        Files.writeString(runDir.resolve("personal-provider-config.json"), Json.render(new Json.Obj(rootFields)));
    }
}
