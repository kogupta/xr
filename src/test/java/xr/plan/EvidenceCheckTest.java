package xr.plan;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static xr.plan.EvidenceCheck.Result.*;

class EvidenceCheckTest {
    @TempDir
    Path project;

    void source() throws IOException {
        Files.createDirectories(project.resolve("src"));
        Files.writeString(project.resolve("src/A.java"), String.join("\n",
                "class A {", "  int size;", "  Object get(String key) {", "    return cache.get(key);", "  }", "}"));
    }

    @Test
    void verifiedWhenLineExistsAndQuoteIsNear() throws IOException {
        source();
        assertEquals(VERIFIED, EvidenceCheck.check("src/A.java:3 `return cache.get(key);` never checks null", project));
        assertEquals(VERIFIED, EvidenceCheck.check("src/A.java:2-4 has no null check", project));
    }

    @Test
    void quoteNotNearTheCitedLine() throws IOException {
        source();
        assertEquals(QUOTE_MISMATCH, EvidenceCheck.check("src/A.java:1 `return cache.remove(key);`", project));
    }

    @Test
    void missingFileOrLinePastTheEnd() throws IOException {
        source();
        assertEquals(BAD_REF, EvidenceCheck.check("src/B.java:3 `whatever it is`", project));
        assertEquals(BAD_REF, EvidenceCheck.check("src/A.java:40", project));
    }

    @Test
    void noCitation() {
        assertEquals(NO_REF, EvidenceCheck.check("the plan never says how errors are reported", project));
    }

    @Test
    void whitespaceAndTrailingEllipsisDoNotMatter() throws IOException {
        source();
        assertEquals(VERIFIED, EvidenceCheck.check("src/A.java:4 \"return   cache.get(...\"", project));
    }
}
