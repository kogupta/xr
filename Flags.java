package xr;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

record Flags(Map<String, String> named, List<String> positional) {
    /// Flags that take no value: their presence is the value "true".
    static final List<String> SWITCHES = List.of("no-loop", "json");

    static Flags parse(List<String> args) {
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

    Optional<String> get(String name) {
        return Optional.ofNullable(named.get(name));
    }

    String required(String name, String hint) {
        return get(name).orElseThrow(() -> new UserError("--" + name + " is required (" + hint + ")"));
    }
}
