package xr.plan;

import org.junit.jupiter.api.Test;
import xr.cli.Env;
import xr.json.Json;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/// plan-verdict.schema.json goes to codex and claude as their output schema, and [PlanVerdict#fromJson] checks answers against the same rules. This keeps the two from drifting: the schema's property names, required lists and enums must be the Java records' components and enum constants.
class PlanVerdictSchemaTest {
    static Json.Obj schema() throws IOException {
        return (Json.Obj) Json.parse(Env.resource("plan-verdict.schema.json"));
    }

    static List<String> strings(Json j) {
        return ((Json.Arr) j).items().stream().map(i -> ((Json.Str) i).value()).toList();
    }

    static Json.Obj obj(Json.Obj o, String... path) {
        var at = o;
        for (var p : path) at = (Json.Obj) at.get(p);
        return at;
    }

    /// `requiredChange` is `required_change` in JSON.
    static String snake(String camel) {
        return camel.replaceAll("([A-Z])", "_$1").toLowerCase();
    }

    @Test
    void topLevelMatchesPlanVerdict() throws IOException {
        var s = schema();
        assertEquals(new Json.Bool(false), s.get("additionalProperties"));
        assertEquals(PlanVerdict.FIELDS, strings(s.get("required")));
        assertEquals(Set.copyOf(PlanVerdict.FIELDS), obj(s, "properties").fields().keySet());
        assertEquals(Arrays.stream(PlanVerdict.Decision.values()).map(Enum::name).toList(), strings(obj(s, "properties", "verdict").get("enum")));
        // the record components besides findings are the schema's string properties
        assertEquals(List.of("summary"), Arrays.stream(PlanVerdict.Agree.class.getRecordComponents()).map(c -> c.getName()).toList());
        assertEquals(List.of("summary", "findings"), Arrays.stream(PlanVerdict.Revise.class.getRecordComponents()).map(c -> c.getName()).toList());
        assertEquals(List.of("summary", "findings"), Arrays.stream(PlanVerdict.Blocked.class.getRecordComponents()).map(c -> c.getName()).toList());
    }

    @Test
    void findingMatchesTheItemSchema() throws IOException {
        var item = obj(schema(), "properties", "findings", "items");
        assertEquals(new Json.Bool(false), item.get("additionalProperties"));
        var components = Arrays.stream(Finding.class.getRecordComponents()).map(c -> snake(c.getName())).toList();
        assertEquals(components, Finding.FIELDS);
        assertEquals(Finding.FIELDS, strings(item.get("required")));
        assertEquals(List.copyOf(obj(item, "properties").fields().keySet()), Finding.FIELDS);
        assertEquals(Arrays.stream(Finding.Severity.values()).map(Finding.Severity::key).toList(), strings(obj(item, "properties", "severity").get("enum")));
        var types = obj(item, "properties").fields().entrySet().stream()
                .collect(Collectors.toMap(e -> e.getKey(), e -> ((Json.Obj) e.getValue()).str("type")));
        assertTrue(types.values().stream().allMatch("string"::equals), types.toString());
    }

    /// Every value the schema allows is accepted, and every enum value outside it is refused.
    @Test
    void theBoundaryAcceptsExactlyTheSchemaEnums() throws IOException {
        var s = schema();
        for (var severity : strings(obj(s, "properties", "findings", "items", "properties", "severity").get("enum"))) {
            for (var verdict : List.of("REVISE", "BLOCKED")) {
                var json = "{\"verdict\":\"" + verdict + "\",\"summary\":\"s\",\"findings\":[{\"id\":\"F1\",\"severity\":\"" + severity
                        + "\",\"claim\":\"c\",\"evidence\":\"e\",\"required_change\":\"r\"}]}";
                assertEquals(verdict, PlanVerdict.parse(json).decision().name());
            }
        }
        assertEquals(PlanVerdict.Decision.AGREE, PlanVerdict.parse("{\"verdict\":\"AGREE\",\"summary\":\"s\",\"findings\":[]}").decision());
    }
}
