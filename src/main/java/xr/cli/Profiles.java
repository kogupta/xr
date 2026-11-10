package xr.cli;

import xr.json.Json;
import xr.model.Effort;
import xr.model.ModelArg;
import xr.plan.Calibration;
import xr.session.Kind;
import xr.session.Review;
import xr.session.Reviews;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/// Named model and effort bundles, `${XDG_CONFIG_HOME:-~/.config}/xr/profiles.json`: `{"profiles": [{"name", "model": "<harness>:<model>", "thinking", "kinds": ["review", ...], "notes"}]}`. `--profile <name>` on `start`, `impl`, `plan`, `chore` and `ask` stands for the profile's `--model` and `--thinking`; the launch validates them against the live model list as it does typed flags. A chore profile has no thinking level (the agy model id carries its effort) and no other kind.
public final class Profiles {
    private Profiles() {}

    public static final String FILE = "profiles.json";

    static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9._-]*");

    public record Profile(String name, String model, Optional<Effort> thinking, Set<Kind.Name> kinds, String notes) {
        public Profile {
            if (name == null || !NAME.matcher(name).matches()) throw new IllegalArgumentException("a profile name is lower-case letters, digits, '.', '_' and '-': " + name);
            if (!(ModelArg.parse(model) instanceof ModelArg.Prefixed)) throw new IllegalArgumentException("profile " + name + ": model reads <harness>:<model>, got " + model);
            kinds = Set.copyOf(kinds);
            if (kinds.isEmpty()) throw new IllegalArgumentException("profile " + name + " lists no kinds");
            var chore = kinds.contains(Kind.Name.CHORE);
            if (chore && kinds.size() > 1) throw new IllegalArgumentException("profile " + name + ": a chore profile is for chores only");
            if (chore && thinking.isPresent()) throw new IllegalArgumentException("profile " + name + ": a chore has no thinking level; the agy model id carries its effort");
            if (!chore && thinking.isEmpty()) throw new IllegalArgumentException("profile " + name + " has no thinking level");
            if (notes == null) notes = "";
        }

        /// `harness` of `<harness>:<model>`.
        public String harness() {
            return model.substring(0, model.indexOf(':'));
        }

        /// `model` of `<harness>:<model>`.
        public String modelId() {
            return model.substring(model.indexOf(':') + 1);
        }

        /// The kinds in the order `xr` lists them.
        public List<String> kindKeys() {
            return EnumSet.copyOf(kinds).stream().map(Kind.Name::key).toList();
        }
    }

    public static Path file() {
        return Reviews.CONFIG.resolve(FILE);
    }

    /// The profiles of the config file; none when it does not exist. A file that does not parse, or a profile that breaks a rule, is a usage error naming the file.
    public static List<Profile> load() throws IOException {
        var path = file();
        if (!Files.exists(path)) return List.of();
        try {
            return parse(Files.readString(path));
        } catch (IllegalArgumentException e) {
            throw new UserError(path + ": " + e.getMessage());
        }
    }

    static List<Profile> parse(String text) {
        if (!(Json.tryParse(text).orElse(null) instanceof Json.Obj root) || !(root.get("profiles") instanceof Json.Arr(List<Json> items))) {
            throw new IllegalArgumentException("not a JSON object with a \"profiles\" array");
        }
        var out = new ArrayList<Profile>();
        for (var item : items) {
            if (!(item instanceof Json.Obj o)) throw new IllegalArgumentException("a profile is not an object");
            var name = o.str("name");
            var kinds = EnumSet.noneOf(Kind.Name.class);
            if (!(o.get("kinds") instanceof Json.Arr(List<Json> ks))) throw new IllegalArgumentException("profile " + name + " has no kinds array");
            for (var k : ks) {
                var key = k instanceof Json.Str(var s) ? s : String.valueOf(k);
                kinds.add(Kind.Name.of(key).orElseThrow(() -> new IllegalArgumentException("profile " + name + ": unknown kind " + key + " (review, impl, plan, chore)")));
            }
            Optional<Effort> thinking;
            try {
                thinking = Optional.ofNullable(o.str("thinking")).map(Effort::parse);
            } catch (UserError e) {
                throw new IllegalArgumentException("profile " + name + ": " + e.getMessage());
            }
            var model = o.str("model");
            if (model == null) throw new IllegalArgumentException("profile " + name + " has no model");
            try {
                out.add(new Profile(name, model, thinking, kinds, o.str("notes")));
            } catch (UserError e) {
                throw new IllegalArgumentException("profile " + name + ": " + e.getMessage());
            }
            if (out.stream().filter(p -> p.name().equals(name)).count() > 1) throw new IllegalArgumentException("profile " + name + " appears twice");
        }
        return List.copyOf(out);
    }

    static Profile named(String name) throws IOException {
        var all = load();
        return all.stream().filter(p -> p.name().equals(name)).findFirst().orElseThrow(() -> new UserError("no profile " + name + " in " + file()
                + (all.isEmpty() ? "" : "; profiles: " + String.join(", ", all.stream().map(Profile::name).toList()))));
    }

    /// The flags with `--profile <name>` replaced by the profile's `--model` and `--thinking`, for a launch of kind `verb`. A profile together with a typed `--model` or `--thinking` is a usage error, and so is a profile that does not list the kind.
    static Flags expand(Flags f, Kind.Name verb) throws IOException {
        var name = f.get("profile");
        if (name.isEmpty()) return f;
        for (var k : List.of("model", "thinking")) {
            if (f.get(k).isPresent()) throw new UserError("--profile " + name.get() + " sets the model and thinking level; drop --" + k + " or --profile");
        }
        var p = named(name.get());
        if (!p.kinds().contains(verb)) throw new UserError("profile " + p.name() + " is for " + String.join(", ", p.kindKeys()) + ", not " + verb.key());
        var named = new LinkedHashMap<>(f.named());
        named.remove("profile");
        named.put("model", p.model());
        p.thinking().ifPresent(t -> named.put("thinking", t.key()));
        return new Flags(named, f.positional());
    }

    /// The flags of an `xr ask` on `session` with `--profile <name>` replaced by its `--thinking`: the profile must run the session's own model and list its kind, since an ask cannot change the model.
    static Flags expandAsk(Flags f, Review session) throws IOException {
        var name = f.get("profile");
        if (name.isEmpty()) return f;
        if (f.get("thinking").isPresent()) throw new UserError("--profile " + name.get() + " sets the thinking level; drop --thinking or --profile");
        var p = named(name.get());
        var runs = session.harness().name() + ":" + session.model();
        if (!p.model().equals(runs)) {
            throw new UserError("profile " + p.name() + " runs " + p.model() + ", session " + session.id() + " runs " + runs + "; an ask keeps the model (start a new session with --profile " + p.name() + ")");
        }
        if (!p.kinds().contains(session.kind().name())) throw new UserError("profile " + p.name() + " is for " + String.join(", ", p.kindKeys()) + ", not " + session.kind().key());
        var named = new LinkedHashMap<>(f.named());
        named.remove("profile");
        p.thinking().ifPresent(t -> named.put("thinking", t.key()));
        return new Flags(named, f.positional());
    }

    /// What `xr calib` knows of a profile's model: its rows for the profile's harness, model and kinds, summed over effort levels.
    public record Figures(int findings, int checked, int verified, int independentAccepted, int independentRejected) {
        public Optional<Double> precision() {
            var n = independentAccepted + independentRejected;
            return n < Calibration.MIN_LABELS ? Optional.empty() : Optional.of((double) independentAccepted / n);
        }
    }

    static Optional<Figures> figures(Profile p, Map<Calibration.Reviewer, Calibration.Row> rows) {
        int findings = 0, checked = 0, verified = 0, ia = 0, ir = 0;
        var any = false;
        for (var e : rows.entrySet()) {
            var r = e.getKey();
            if (!r.harness().equals(p.harness()) || !r.model().equals(p.modelId()) || Kind.Name.of(r.kind()).map(k -> !p.kinds().contains(k)).orElse(true)) continue;
            var row = e.getValue();
            any = true;
            findings += row.findings;
            checked += row.checked;
            verified += row.verified;
            ia += row.independentAccepted;
            ir += row.independentRejected;
        }
        return any ? Optional.of(new Figures(findings, checked, verified, ia, ir)) : Optional.empty();
    }

    /// `xr profiles [--json]`: every profile with what `xr calib` knows of its model for its kinds.
    public static void list(Flags f) throws IOException {
        var profiles = load();
        var rows = Calibration.rows(Reviews.history(), Set.of());
        if (f.get("json").isPresent()) {
            var out = new ArrayList<Object>();
            for (var p : profiles) {
                var m = new LinkedHashMap<String, Object>();
                m.put("name", p.name());
                m.put("model", p.model());
                m.put("thinking", p.thinking().map(Effort::key).orElse(null));
                m.put("kinds", p.kindKeys());
                m.put("notes", p.notes());
                m.put("calib", figures(p, rows).map(x -> {
                    var c = new LinkedHashMap<String, Object>();
                    c.put("findings", x.findings());
                    c.put("evidenceChecked", x.checked());
                    c.put("evidenceVerified", x.verified());
                    c.put("independentAccepted", x.independentAccepted());
                    c.put("independentRejected", x.independentRejected());
                    c.put("precision", x.precision().orElse(null));
                    return (Object) c;
                }).orElse(null));
                out.add(m);
            }
            IO.println(Json.write(out));
            return;
        }
        if (profiles.isEmpty()) {
            IO.println("no profiles; write them to " + file());
            return;
        }
        for (var p : profiles) {
            var calib = figures(p, rows).map(x -> "findings=" + x.findings() + " evidence=" + x.verified() + "/" + x.checked() + " indep=" + x.independentAccepted() + "/"
                    + x.independentRejected() + " prec=" + x.precision().map(d -> String.format("%.2f", d)).orElse("n<" + Calibration.MIN_LABELS)).orElse("no findings recorded");
            System.out.printf("%-14s %-34s %-7s %-16s %s%n", p.name(), p.model(), p.thinking().map(Effort::key).orElse("-"), String.join(",", p.kindKeys()), calib);
            if (!p.notes().isBlank()) IO.println("  " + p.notes());
        }
    }
}
