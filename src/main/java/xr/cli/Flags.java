package xr.cli;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public record Flags(Map<String, String> named, List<String> positional) {
    /// Flags that take no value: their presence is the value "true".
    static final List<String> SWITCHES = List.of("json", "refresh", "detach", "reset-breaker", "any", "all", "attention", "write");

    /// Help tokens used as flag values are data, just as in read().
    public static boolean helpRequested(List<String> args) {
        for (int i = 0; i < args.size(); i++) {
            var arg = args.get(i);
            if (arg.equals("--help") || arg.equals("-h")) return true;
            if (arg.startsWith("--") && arg.length() > 2 && arg.indexOf('=') < 0
                    && !SWITCHES.contains(arg.substring(2)) && i + 1 < args.size()) i++;
        }
        return false;
    }

    /// `allowed` are the flags this command takes; any other `--flag` is an error, so a typo never passes as an unused flag.
    public static Flags parse(List<String> args, String... allowed) {
        return parse(args, List.of(), allowed);
    }

    public static Flags parse(List<String> args, List<String> common, String... more) {
        var allowed = new ArrayList<>(common);
        allowed.addAll(List.of(more));
        var flags = read(args);
        for (var name : flags.named().keySet()) {
            if (!allowed.contains(name)) {
                throw new UserError("unknown flag --" + name + (allowed.isEmpty() ? "; this command takes none" : "; valid: --" + String.join(", --", allowed)));
            }
        }
        return flags;
    }

    private static Flags read(List<String> args) {
        var named = new LinkedHashMap<String, String>();
        var pos = new ArrayList<String>();
        for (int i = 0; i < args.size(); i++) {
            var a = args.get(i);
            if (a.startsWith("--") && a.length() > 2) {
                var eq = a.indexOf('=');
                if (eq > 0) {
                    named.put(a.substring(2, eq), a.substring(eq + 1));
                } else if (SWITCHES.contains(a.substring(2))) {
                    named.put(a.substring(2), "true");
                } else if (i + 1 < args.size()) {
                    named.put(a.substring(2), args.get(++i));
                } else {
                    throw new UserError("flag " + a + " needs a value");
                }
            } else {
                pos.add(a);
            }
        }
        return new Flags(named, pos);
    }

    public Optional<String> get(String name) {
        return Optional.ofNullable(named.get(name));
    }

    public String required(String name, String hint) {
        return get(name).orElseThrow(() -> new UserError("--" + name + " is required (" + hint + ")"));
    }
}
