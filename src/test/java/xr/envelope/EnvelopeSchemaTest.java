package xr.envelope;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import xr.cli.Env;
import xr.json.Json;

import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/// envelope-verdict.schema.json and envelope-report.schema.json go to codex and claude as their output schema, and [Envelope#fromJson] checks answers by the same rules: this keeps the schema files, the generated verdict sub-schema and the Java matrix in step.
class EnvelopeSchemaTest {
    static Json.Obj schema(Envelope.Expect e) throws Exception {
        return (Json.Obj) Json.parse(Envelope.schema(e));
    }

    static Json.Obj obj(Json j, String... path) {
        var at = (Json.Obj) j;
        for (var p : path) at = (Json.Obj) at.get(p);
        return at;
    }

    static List<String> strings(Json j) {
        return ((Json.Arr) j).items().stream().map(i -> ((Json.Str) i).value()).toList();
    }

    /// The non-null alternative of a nullable property.
    static Json.Obj nonNull(Json.Obj schema, String property) {
        var alternatives = ((Json.Arr) obj(schema, "properties", property).get("anyOf")).items();
        assertEquals(2, alternatives.size(), property);
        assertEquals(Json.parse("{\"type\":\"null\"}"), alternatives.get(1), property + " is nullable");
        return (Json.Obj) alternatives.getFirst();
    }

    @ParameterizedTest
    @EnumSource(Envelope.Expect.class)
    void everyTopLevelKeyIsRequiredAndNullable(Envelope.Expect expect) throws Exception {
        var s = schema(expect);
        assertEquals(new Json.Bool(false), s.get("additionalProperties"));
        assertEquals(Envelope.FIELDS, strings(s.get("required")));
        assertEquals(Envelope.FIELDS, List.copyOf(obj(s, "properties").fields().keySet()));
        assertEquals(Arrays.stream(Envelope.Status.values()).map(Envelope.Status::key).toList(), strings(obj(s, "properties", "status").get("enum")));
        var questions = obj(nonNull(s, "questions"), "items");
        assertEquals(List.of("id", "question", "options", "blocks"), strings(questions.get("required")));
        assertEquals(new Json.Bool(false), questions.get("additionalProperties"));
        var blocked = nonNull(s, "blocked");
        assertEquals(List.of("reason", "detail"), strings(blocked.get("required")));
        assertEquals(Arrays.stream(Envelope.Reason.values()).map(Envelope.Reason::key).toList(), strings(obj(blocked, "properties", "reason").get("enum")));
        // the payload the other kind carries is always null
        var forbidden = expect == Envelope.Expect.VERDICT ? "report" : "verdict";
        assertEquals(Json.parse("{\"type\":\"null\"}"), obj(s, "properties", forbidden));
    }

    @Test
    void theVerdictSubSchemaIsPlanVerdictSchema() throws Exception {
        var planVerdict = Json.parse(Env.resource("plan-verdict.schema.json"));
        assertEquals(planVerdict, nonNull(schema(Envelope.Expect.VERDICT), "verdict"));
    }

    @Test
    void theReportSchemaMatchesTheParser() throws Exception {
        var report = nonNull(schema(Envelope.Expect.REPORT), "report");
        assertEquals(new Json.Bool(false), report.get("additionalProperties"));
        assertEquals(List.of("files_modified", "report_path"), strings(report.get("required")));
        // what the parser accepts and what toJson writes has exactly these keys
        var written = Envelope.toJson(new Envelope.Done("s", new Envelope.Report(List.of("a"), java.util.Optional.empty())));
        assertEquals(Set.copyOf(Envelope.FIELDS), written.keySet());
        assertEquals(Set.of("files_modified", "report_path"), ((java.util.Map<?, ?>) written.get("report")).keySet());
    }
}
