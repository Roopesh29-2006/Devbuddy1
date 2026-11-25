package com.proofix.runner.angio;

import com.proofix.runner.graph.store.DyeAim;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentConfigTest {

    private static DyeAim.Aim aim() {
        SortedMap<String, SortedSet<String>> m = new TreeMap<>();
        m.put("shop.CartItemRepository", new TreeSet<>(List.of("findById", "findIdsByCartId")));
        m.put("shop.CheckoutService", new TreeSet<>(List.of("checkout")));
        return new DyeAim.Aim("POST", "/checkout", m, new TreeSet<>(), false);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> at(Map<String, Object> m, String... keys) {
        Object cur = m;
        for (String k : keys) cur = ((Map<String, Object>) cur).get(k);
        return (Map<String, Object>) cur;
    }

    @Test
    @SuppressWarnings("unchecked")
    void writesFileExporterAndMethodIncludes() throws Exception {
        Path traces = Path.of("target", "angio-live", "traces.jsonl");
        String yaml = AgentConfig.yaml(aim(), traces);
        Map<String, Object> doc = new Yaml(new SafeConstructor(new LoaderOptions())).load(yaml);
        assertEquals("1.2", doc.get("file_format"));
        assertTrue(!doc.containsKey("meter_provider") && !doc.containsKey("logger_provider"), "metrics and logs off");
        Map<String, Object> batch = (Map<String, Object>) ((List<Map<String, Object>>) at(doc, "tracer_provider")
                .get("processors")).get(0).get("batch");
        assertEquals(500, batch.get("schedule_delay"));
        assertEquals(Map.of("ratio", 0.02), at(doc, "tracer_provider", "sampler", "parent_based", "root",
                "trace_id_ratio_based"));
        assertEquals(200_000, batch.get("max_queue_size"));
        String out = (String) at(batch, "exporter", "otlp_file/development").get("output_stream");
        assertTrue(out.startsWith("file:///") && out.endsWith("/angio-live/traces.jsonl"), out);
        assertEquals(List.of("hibernate"), at(doc, "distribution", "javaagent", "instrumentation").get("disabled"));
        List<Map<String, Object>> include = (List<Map<String, Object>>) at(doc, "instrumentation/development", "java",
                "methods").get("include");
        assertEquals(List.of(
                Map.of("class", "shop.CartItemRepository", "methods", List.of(Map.of("name", "findById"),
                        Map.of("name", "findIdsByCartId"))),
                Map.of("class", "shop.CheckoutService", "methods", List.of(Map.of("name", "checkout")))), include);
        assertEquals("shop.CartItemRepository[findById,findIdsByCartId];shop.CheckoutService[checkout]",
                aim().includeSetting());
    }

    @Test
    void fileUriForWindowsAndUnixPaths() throws Exception {
        String uri = AgentConfig.fileUri(Path.of("x", "traces.jsonl"));
        assertTrue(uri.startsWith("file:///") && !uri.contains("\\") && !uri.startsWith("file:////"), uri);
    }

    @Test
    void pathsThatNeedEscapingAreRefused() {
        AngioException e = assertThrows(AngioException.class,
                () -> AgentConfig.fileUri(Path.of("with space", "traces.jsonl")));
        assertTrue(e.getMessage().contains("devbuddy.data.dir"), e.getMessage());
        assertThrows(AngioException.class, () -> AgentConfig.fileUri(Path.of("café", "t.jsonl")));
    }

    @Test
    @SuppressWarnings("unchecked")
    void theSampleRatioIsConfigurableWithinBounds() throws Exception {
        Path traces = Path.of("target", "angio-live", "traces.jsonl");
        Map<String, Object> doc = new Yaml(new SafeConstructor(new LoaderOptions())).load(AgentConfig.yaml(aim(), traces, 0.1));
        assertEquals(Map.of("ratio", 0.1), at(doc, "tracer_provider", "sampler", "parent_based", "root", "trace_id_ratio_based"));
        doc = new Yaml(new SafeConstructor(new LoaderOptions())).load(AgentConfig.yaml(aim(), traces, 1.0));
        assertEquals(Map.of("ratio", 1.0), at(doc, "tracer_provider", "sampler", "parent_based", "root", "trace_id_ratio_based"));
        assertEquals(0.001, AgentConfig.checkSample(0.001));
        for (double bad : new double[] {0.0009, 0, -0.1, 1.0001, Double.NaN, Double.POSITIVE_INFINITY}) {
            assertThrows(AngioException.class, () -> AgentConfig.yaml(aim(), traces, bad), String.valueOf(bad));
        }
    }
}
