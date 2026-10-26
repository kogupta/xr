package xr.json;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

public sealed interface Json {
    record Obj(Map<String, Json> fields) implements Json {
        public Json get(String k) {
            return fields.get(k);
        }

        public String str(String k) {
            return fields.get(k) instanceof Str(var s) ? s : null;
        }

        public double num(String k) {
            return fields.get(k) instanceof Num(var d) ? d : 0;
        }
    }

    record Arr(List<Json> items) implements Json {}

    record Str(String value) implements Json {}

    record Num(double value) implements Json {}

    record Bool(boolean value) implements Json {}

    record Null() implements Json {}

    /// The value of a whole JSON text. Malformed or truncated text throws IllegalArgumentException.
    static Json parse(String s) {
        return JsonParser.parse(s);
    }

    /// The value of a line that may be cut off or not JSON at all (a log still being written): empty when it does not parse.
    static java.util.Optional<Json> tryParse(String s) {
        try {
            return java.util.Optional.of(parse(s));
        } catch (IllegalArgumentException e) {
            return java.util.Optional.empty();
        }
    }

    static String write(Object v) {
        return switch (v) {
            case null -> "null";
            case String s -> quote(s);
            case Number n -> n.toString();
            case Boolean b -> b.toString();
            case Map<?, ?> m -> m.entrySet().stream()
                    .map(e -> quote(e.getKey().toString()) + ":" + write(e.getValue()))
                    .collect(Collectors.joining(",", "{", "}"));
            case List<?> l -> l.stream().map(Json::write).collect(Collectors.joining(",", "[", "]"));
            case Json j -> render(j);
            default -> quote(v.toString());
        };
    }

    /// Compact JSON text of a parsed value, for a value that arrives as an object rather than as text.
    static String render(Json v) {
        return switch (v) {
            case Obj o -> o.fields().entrySet().stream()
                    .map(e -> quote(e.getKey()) + ":" + render(e.getValue()))
                    .collect(Collectors.joining(",", "{", "}"));
            case Arr a -> a.items().stream().map(Json::render).collect(Collectors.joining(",", "[", "]"));
            case Str s -> quote(s.value());
            case Num n -> n.value() == Math.rint(n.value()) && Math.abs(n.value()) < 1e15
                    ? String.valueOf((long) n.value()) : String.valueOf(n.value());
            case Bool b -> String.valueOf(b.value());
            case Null _ -> "null";
        };
    }

    static String quote(String s) {
        var b = new StringBuilder("\"");
        for (var c : s.toCharArray()) {
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> {
                    if (c < 0x20) b.append("\\u%04x".formatted((int) c));
                    else b.append(c);
                }
            }
        }
        return b.append('"').toString();
    }
}

/// A recursive-descent JSON parser. Every read is bounds-checked, so truncated text fails with IllegalArgumentException, and nesting deeper than [#MAX_DEPTH] fails the same way instead of overflowing the stack.
final class JsonParser {
    static final int MAX_DEPTH = 256;
    private final String s;
    private int i;
    private int depth;

    private JsonParser(String s) {
        this.s = s;
    }

    static Json parse(String s) {
        var p = new JsonParser(s);
        var v = p.value();
        p.ws();
        if (p.i != s.length()) throw new IllegalArgumentException("trailing data at " + p.i);
        return v;
    }

    private char at() {
        if (i >= s.length()) throw new IllegalArgumentException("unexpected end at " + i);
        return s.charAt(i);
    }

    private void ws() {
        while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
    }

    private Json value() {
        ws();
        return switch (at()) {
            case '{' -> nested(this::obj);
            case '[' -> nested(this::arr);
            case '"' -> new Json.Str(str());
            case 't' -> lit("true", new Json.Bool(true));
            case 'f' -> lit("false", new Json.Bool(false));
            case 'n' -> lit("null", new Json.Null());
            default -> num();
        };
    }

    private Json nested(java.util.function.Supplier<Json> body) {
        if (++depth > MAX_DEPTH) throw new IllegalArgumentException("nested deeper than " + MAX_DEPTH + " at " + i);
        var v = body.get();
        depth--;
        return v;
    }

    private Json lit(String word, Json v) {
        if (!s.startsWith(word, i)) throw new IllegalArgumentException("bad literal at " + i);
        i += word.length();
        return v;
    }

    private Json obj() {
        var m = new LinkedHashMap<String, Json>();
        i++;
        ws();
        if (at() == '}') {
            i++;
            return new Json.Obj(m);
        }
        while (true) {
            ws();
            var k = str();
            ws();
            expect(':');
            m.put(k, value());
            ws();
            if (at() == ',') {
                i++;
                continue;
            }
            expect('}');
            return new Json.Obj(m);
        }
    }

    private Json arr() {
        var l = new ArrayList<Json>();
        i++;
        ws();
        if (at() == ']') {
            i++;
            return new Json.Arr(l);
        }
        while (true) {
            l.add(value());
            ws();
            if (at() == ',') {
                i++;
                continue;
            }
            expect(']');
            return new Json.Arr(l);
        }
    }

    private String str() {
        expect('"');
        var b = new StringBuilder();
        while (true) {
            var c = at();
            i++;
            if (c == '"') return b.toString();
            if (c != '\\') {
                b.append(c);
                continue;
            }
            var e = at();
            i++;
            switch (e) {
                case 'n' -> b.append('\n');
                case 't' -> b.append('\t');
                case 'r' -> b.append('\r');
                case 'b' -> b.append('\b');
                case 'f' -> b.append('\f');
                case 'u' -> {
                    if (i + 4 > s.length()) throw new IllegalArgumentException("unexpected end in \\u escape at " + i);
                    try {
                        b.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                    } catch (NumberFormatException bad) {
                        throw new IllegalArgumentException("bad \\u escape at " + i);
                    }
                    i += 4;
                }
                default -> b.append(e);
            }
        }
    }

    private Json num() {
        int st = i;
        while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) i++;
        if (st == i) throw new IllegalArgumentException("unexpected '" + at() + "' at " + i);
        try {
            return new Json.Num(Double.parseDouble(s.substring(st, i)));
        } catch (NumberFormatException bad) {
            throw new IllegalArgumentException("bad number at " + st);
        }
    }

    private void expect(char c) {
        if (at() != c) throw new IllegalArgumentException("expected '" + c + "' at " + i);
        i++;
    }
}
