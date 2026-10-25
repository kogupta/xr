package xr;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

sealed interface Json {
    record Obj(Map<String, Json> fields) implements Json {
        Json get(String k) {
            return fields.get(k);
        }

        String str(String k) {
            return fields.get(k) instanceof Str(var s) ? s : null;
        }

        double num(String k) {
            return fields.get(k) instanceof Num(var d) ? d : 0;
        }
    }

    record Arr(List<Json> items) implements Json {}

    record Str(String value) implements Json {}

    record Num(double value) implements Json {}

    record Bool(boolean value) implements Json {}

    record Null() implements Json {}

    static Json parse(String s) {
        var p = new Parser(s);
        var v = p.value();
        p.ws();
        if (p.i != s.length()) throw new IllegalArgumentException("trailing data at " + p.i);
        return v;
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
            case Num n -> String.valueOf(n.value());
            case Bool b -> String.valueOf(b.value());
            case Null nil -> "null";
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

    final class Parser {
        final String s;
        int i;

        Parser(String s) {
            this.s = s;
        }

        void ws() {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
        }

        Json value() {
            ws();
            if (i >= s.length()) throw new IllegalArgumentException("unexpected end");
            return switch (s.charAt(i)) {
                case '{' -> obj();
                case '[' -> arr();
                case '"' -> new Str(str());
                case 't' -> lit("true", new Bool(true));
                case 'f' -> lit("false", new Bool(false));
                case 'n' -> lit("null", new Null());
                default -> num();
            };
        }

        Json lit(String word, Json v) {
            if (!s.startsWith(word, i)) throw new IllegalArgumentException("bad literal at " + i);
            i += word.length();
            return v;
        }

        Obj obj() {
            var m = new LinkedHashMap<String, Json>();
            i++;
            ws();
            if (s.charAt(i) == '}') {
                i++;
                return new Obj(m);
            }
            while (true) {
                ws();
                var k = str();
                ws();
                expect(':');
                m.put(k, value());
                ws();
                if (s.charAt(i) == ',') {
                    i++;
                    continue;
                }
                expect('}');
                return new Obj(m);
            }
        }

        Arr arr() {
            var l = new ArrayList<Json>();
            i++;
            ws();
            if (s.charAt(i) == ']') {
                i++;
                return new Arr(l);
            }
            while (true) {
                l.add(value());
                ws();
                if (s.charAt(i) == ',') {
                    i++;
                    continue;
                }
                expect(']');
                return new Arr(l);
            }
        }

        String str() {
            expect('"');
            var b = new StringBuilder();
            while (true) {
                var c = s.charAt(i++);
                if (c == '"') return b.toString();
                if (c != '\\') {
                    b.append(c);
                    continue;
                }
                var e = s.charAt(i++);
                switch (e) {
                    case 'n' -> b.append('\n');
                    case 't' -> b.append('\t');
                    case 'r' -> b.append('\r');
                    case 'b' -> b.append('\b');
                    case 'f' -> b.append('\f');
                    case 'u' -> {
                        b.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                        i += 4;
                    }
                    default -> b.append(e);
                }
            }
        }

        Num num() {
            int st = i;
            while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) i++;
            if (st == i) throw new IllegalArgumentException("unexpected '" + s.charAt(i) + "' at " + i);
            return new Num(Double.parseDouble(s.substring(st, i)));
        }

        void expect(char c) {
            if (s.charAt(i) != c) throw new IllegalArgumentException("expected '" + c + "' at " + i);
            i++;
        }
    }
}
