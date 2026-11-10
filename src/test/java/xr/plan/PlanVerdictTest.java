package xr.plan;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import xr.cli.ExitCode;
import xr.json.Json;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PlanVerdictTest {
    static String fixture(String name) throws IOException, URISyntaxException {
        return Files.readString(Path.of(PlanVerdictTest.class.getResource("/fixtures/verdict/" + name).toURI()));
    }

    /// The cases README.md names for `xr verdict-check`: one per exit code.
    @ParameterizedTest
    @CsvSource({
            "agree.md, OK, 0",
            "revise.md, REVISE, 2",
            "fenced-revise.md, REVISE, 1",
            "blocked.md, BLOCKED, 1",
    })
    void validFixtures(String file, ExitCode exit, int findings) throws Exception {
        var v = PlanVerdict.parse(fixture(file));
        assertEquals(exit, PlanVerdict.exitCode(v));
        assertEquals(findings, v.findings().size());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "agree-with-findings.md | AGREE with 1 finding(s)",
            "revise-no-findings.md | REVISE with no findings",
            "bad-json.md | the fenced json does not parse",
    })
    void malformedFixtures(String file, String why) throws Exception {
        var e = assertThrows(MalformedVerdict.class, () -> PlanVerdict.parse(fixture(file)));
        assertTrue(e.getMessage().startsWith(why), e.getMessage());
    }

    @Test
    void fixtureFieldsReadIntoTheRecords() throws Exception {
        var v = (PlanVerdict.Revise) PlanVerdict.parse(fixture("revise.md"));
        assertEquals("Two steps are out of order and one criterion is untestable.", v.summary());
        assertEquals(new Finding(new FindingId("F2"), Finding.Severity.MINOR, "The criterion works well cannot be tested.", "PLAN.md acceptance, last bullet",
                "Name a command and its expected output."), v.findings().get(1));
    }

    static final String F1 = "{\"id\":\"F1\",\"severity\":\"major\",\"claim\":\"c\",\"evidence\":\"e\",\"required_change\":\"r\"}";

    static void malformed(String json, String why) {
        var e = assertThrows(MalformedVerdict.class, () -> PlanVerdict.parse(json), json);
        assertTrue(e.getMessage().contains(why), "'" + e.getMessage() + "' should mention '" + why + "'");
    }

    @Test
    void theSchemaRulesAtTheBoundary() {
        malformed("{\"summary\":\"s\",\"findings\":[]}", "'verdict'");
        malformed("{\"verdict\":\"AGREE\",\"findings\":[]}", "'summary'");
        malformed("{\"verdict\":\"AGREE\",\"summary\":\"s\"}", "'findings'");
        malformed("{\"verdict\":\"AGREE\",\"summary\":1,\"findings\":[]}", "'summary'");
        malformed("{\"verdict\":\"MAYBE\",\"summary\":\"s\",\"findings\":[]}", "unknown verdict 'MAYBE'");
        malformed("{\"verdict\":\"agree\",\"summary\":\"s\",\"findings\":[]}", "unknown verdict");
        malformed("{\"verdict\":\"AGREE\",\"summary\":\"s\",\"findings\":[],\"confidence\":0.9}", "'confidence'");
        malformed("{\"verdict\":\"REVISE\",\"summary\":\"s\",\"findings\":[" + F1.replace("}", ",\"line\":3}") + "]}", "finding F1 has a field the schema does not allow: 'line'");
        malformed("{\"verdict\":\"REVISE\",\"summary\":\"s\",\"findings\":[" + F1.replace("major", "critical") + "]}", "unknown severity 'critical'");
        malformed("{\"verdict\":\"REVISE\",\"summary\":\"s\",\"findings\":[" + F1.replace(",\"evidence\":\"e\"", "") + "]}", "'evidence'");
        malformed("{\"verdict\":\"REVISE\",\"summary\":\"s\",\"findings\":[" + F1 + "," + F1 + "]}", "duplicate finding id F1");
        malformed("{\"verdict\":\"REVISE\",\"summary\":\"s\",\"findings\":[" + F1.replace("\"F1\"", "\"\"") + "]}", "empty id");
        malformed("{\"verdict\":\"REVISE\",\"summary\":\"s\",\"findings\":[" + F1.replace("\"F1\"", "\"F 1\"") + "]}", "no whitespace");
        malformed("{\"verdict\":\"REVISE\",\"summary\":\"s\",\"findings\":[\"F1\"]}", "not an object");
        malformed("{\"verdict\":\"BLOCKED\",\"summary\":\"s\",\"findings\":[]}", "BLOCKED with no findings");
        malformed("no verdict here", "no JSON object");
        malformed("```json\n[1]\n```", "not an object");
    }

    @Test
    void theRecordsHoldTheSameRules() {
        var f = new Finding(new FindingId("F1"), Finding.Severity.MINOR, "c", "e", "r");
        assertThrows(MalformedVerdict.class, () -> new PlanVerdict.Revise("s", List.of()));
        assertThrows(MalformedVerdict.class, () -> new PlanVerdict.Blocked("s", List.of(f, f)));
        assertThrows(IllegalArgumentException.class, () -> new FindingId("F=1"));
        assertThrows(NullPointerException.class, () -> new Finding(new FindingId("F1"), null, "c", "e", "r"));
    }

    @Test
    void toJsonParsesBack() {
        var v = new PlanVerdict.Blocked("s", List.of(new Finding(new FindingId("F1"), Finding.Severity.BLOCKING, "c \"q\"", "a.md:1", "r")));
        assertEquals(v, PlanVerdict.fromJson((Json.Obj) Json.parse(Json.write(PlanVerdict.toJson(v)))));
    }

    @Test
    void theLastFencedBlockWins() {
        var text = "first\n```json\n{\"verdict\":\"AGREE\",\"summary\":\"draft\",\"findings\":[]}\n```\nthen\n```json\n"
                + "{\"verdict\":\"REVISE\",\"summary\":\"final\",\"findings\":[" + F1 + "]}\n```\n";
        assertEquals("final", PlanVerdict.parse(text).summary());
    }
}
