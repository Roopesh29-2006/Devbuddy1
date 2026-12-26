package com.proofix.agent.evidence;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The proof packet carries the code's verdict and the answer check's diff, in contract v1's shape. */
class EvidencePacketTest {

    @Test
    void aProofResultBecomesAContractPacket(@TempDir Path tmp) throws Exception {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("ref", "fix/eager-join");
        r.put("what", "branch fix/eager-join");
        r.put("after", "0c1044a");
        r.put("testsBefore", Map.of("summary", "4 passed"));
        r.put("testsAfter", Map.of("summary", "4 passed"));
        r.put("afterLevels", List.of(Map.of("users", 100, "p95Ms", 142.0, "errors", 0, "runId", "a-users-100")));
        r.put("baselineHash", "34004792782755a3");
        r.put("answersDiff", Map.of("same", false, "summary", "changed: row count changed: lines [2] -> [4]",
                "rowCountChanged", List.of("lines [2] -> [4]")));
        r.put("result", "BROKE SOMETHING");
        r.put("comparedAtUsers", 100);
        r.put("broke", List.of("POST /checkout answers changed: row count changed: lines [2] -> [4]"));
        Map<String, Object> p = EvidencePacket.fromProof(r, "POST /checkout", 500, "c1-proof-1", Instant.parse("2026-12-18T02:00:00Z"));
        assertEquals("1", p.get("schemaVersion"));
        assertEquals("proof", p.get("kind"));
        assertEquals(com.proofix.agent.app.FullSpeed.status(), p.get("fullSpeed"), "times with and without it can't be compared");
        assertEquals(Map.of("method", "POST", "path", "/checkout"), p.get("endpoint"));
        assertEquals("BROKE SOMETHING", ((Map<?, ?>) p.get("verdict")).get("result"));
        assertEquals(List.of("lines [2] -> [4]"), ((Map<?, ?>) p.get("correctness")).get("rowCountChanged"));
        assertEquals(Map.of("levels", List.of(100)), p.get("loadProfile"));

        Path f = EvidencePacket.write(EvidencePacket.dir(Map.of(EvidencePacket.DIR_ENV, tmp.toString()), tmp.resolve("x")), p);
        assertEquals("c1-proof-1-POST-_checkout.json", f.getFileName().toString());
        Map<?, ?> back = new ObjectMapper().readValue(Files.readString(f), Map.class);
        assertEquals("2026-12-18T02:00:00Z", back.get("createdAt"));
    }

    @Test
    void theSchemaIsPinnedNextToTheCode() throws Exception {
        Path schema = Path.of("..", "contract", "evidence-packet.v1.schema.json");
        if (!Files.exists(schema)) schema = Path.of("contract", "evidence-packet.v1.schema.json");
        assertTrue(Files.exists(schema), "contract/evidence-packet.v1.schema.json is missing");
        Map<?, ?> s = new ObjectMapper().readValue(Files.readString(schema), Map.class);
        Map<?, ?> props = (Map<?, ?>) s.get("properties");
        for (String k : List.of("schemaVersion", "kind", "runId", "createdAt", "endpoint", "verdict", "correctness", "fullSpeed")) {
            assertTrue(props.containsKey(k), k);
        }
    }
}
