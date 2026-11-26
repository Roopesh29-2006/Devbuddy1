package com.proofix.agent.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.proofix.agent.TestMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * The data notice ("page and step names and test numbers; never your source code, secrets or
 * database contents") holds for what the tools hand the model: no source text or file names,
 * no SQL, no absolute paths.
 */
public class ToolResultsAreSafeTest {

    @TempDir
    Path tmp;

    static final Pattern SQL = Pattern.compile("(?i)\\b(select\\s.+\\sfrom|insert\\s+into|update\\s+\\S+\\s+set|delete\\s+from)\\b");
    static final Pattern ABSOLUTE = Pattern.compile("[A-Za-z]:[\\\\/]|\\\\\\\\|(^|[\\s\"'])/(home|Users|tmp|var|etc|root|mnt)/");

    /** Every leak this test knows how to see, as one list of messages (empty = safe). */
    public static List<String> leaks(String json, Path tmp) {
        List<String> found = new ArrayList<>();
        if (json.contains(".java")) found.add("a source file name");
        if (json.contains("commitSha") || json.contains("sha256") || json.contains("\"line\"")) found.add("map evidence details");
        if (json.contains(TestMap.EVIDENCE_FILE)) found.add("the evidence file");
        if (SQL.matcher(json).find()) found.add("SQL");
        if (ABSOLUTE.matcher(json).find()) found.add("an absolute path");
        if (json.contains(tmp.toAbsolutePath().toString()) || json.contains(tmp.toAbsolutePath().toString().replace('\\', '/'))) {
            found.add("the temp folder");
        }
        if (json.contains(System.getProperty("user.home"))) found.add("the home folder");
        if (json.contains("public ") || json.contains("return ") || json.contains("{\n")) found.add("source text");
        return found;
    }

    @Test
    void readToolResultsHoldNoSourceSqlOrAbsolutePaths() throws Exception {
        Path graph = TestMap.writeWithRun(tmp.resolve("map.rl"));
        ObjectMapper om = new ObjectMapper();
        List<AgentTool> tools = ReadTools.all(graph);
        List<Map<String, Object>> results = List.of(
                tools.get(0).invoke(Map.of()),
                tools.get(1).invoke(Map.of("page", "POST /checkout")),
                tools.get(2).invoke(Map.of()),
                tools.get(3).invoke(Map.of("runId", TestMap.RUN)),
                tools.get(1).invoke(Map.of("page", "POST /nope")),
                ReadTools.all(tmp.resolve("missing.rl")).get(0).invoke(Map.of()));
        for (Map<String, Object> r : results) {
            String json = om.writeValueAsString(r);
            assertFalse(!leaks(json, tmp).isEmpty(), leaks(json, tmp) + " in " + json);
        }
    }

    @Test
    void theCheckItselfCatchesLeaks() {
        assertFalse(leaks("{\"a\":\"SELECT id FROM cart\"}", tmp).isEmpty());
        assertFalse(leaks("{\"a\":\"C:\\\\Users\\\\x\"}", tmp).isEmpty());
        assertFalse(leaks("{\"a\":\" /home/x\"}", tmp).isEmpty());
        assertFalse(leaks("{\"a\":\"CheckoutService.java\"}", tmp).isEmpty());
    }
}
