package com.proofix.runner;

import ai.relatedb.Database;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.proofix.runner.cli.Cli;
import com.proofix.runner.graph.store.RelateNative;
import com.proofix.runner.testutil.Fixtures;
import com.proofix.runner.testutil.RunnerHarness;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** End to end over the quickcart-graph and graph-cases fixtures: scan --graph, then ask. */
class QuickcartGraphFixtureTest {

    @TempDir
    Path tmp;

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SRC = "src/main/java/com/quickcart/";

    private Path repo;
    private Path graph;
    private RunnerHarness.Outcome scanned;

    private void scan(String fixture) {
        repo = Fixtures.load(fixture, tmp);
        rescan();
    }

    private void rescan() {
        graph = tmp.resolve("out/graph.rl");
        scanned = RunnerHarness.scan(repo, tmp.resolve("out"), "--graph", graph.toString());
        assertEquals(0, scanned.exit(), scanned.stderr());
    }

    private byte[] askBytes(String... args) {
        ByteArrayOutputStream so = new ByteArrayOutputStream();
        List<String> all = new ArrayList<>(List.of("ask", graph.toString()));
        all.addAll(List.of(args));
        int exit = new Cli().run(all.toArray(String[]::new), new PrintStream(so, true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
        assertEquals(0, exit);
        return so.toByteArray();
    }

    private JsonNode ask(String... args) {
        try {
            return JSON.readTree(askBytes(args));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<String> endpoints(JsonNode answer) {
        List<String> out = new ArrayList<>();
        answer.get("answers").forEach(a -> out.add(a.get("endpoint").get("method").asText() + " "
                + a.get("endpoint").get("path").asText()));
        return out;
    }

    private int lineOf(String rel, String snippet) {
        try {
            List<String> lines = Files.readAllLines(repo.resolve(rel));
            for (int i = 0; i < lines.size(); i++) if (lines.get(i).contains(snippet)) return i + 1;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        throw new AssertionError(snippet + " not in " + rel);
    }

    /** "rule path:line" of every evidence entry of the i-th path element (node or edge). */
    private static List<String> evidence(JsonNode answer, int i) {
        JsonNode el = answer.get("path").get(i);
        JsonNode x = el.has("node") ? el.get("node") : el.get("edge");
        List<String> out = new ArrayList<>();
        x.get("evidence").forEach(e -> out.add(e.get("rule").asText() + " " + e.get("path").asText() + ":" + e.get("line").asInt()));
        return out;
    }

    private static List<String> keys(JsonNode answer) {
        List<String> out = new ArrayList<>();
        answer.get("path").forEach(el -> out.add(el.has("node") ? el.get("node").get("key").asText()
                : el.get("edge").get("type").asText()));
        return out;
    }

    private int dependencyLine(String kind) {
        for (JsonNode f : scanned.json().get("facts")) {
            if (f.get("name").asText().equals("service") && f.get("value").asText().equals(kind)) {
                return f.get("evidence").get(0).get("line").asInt();
            }
        }
        throw new AssertionError("no service fact " + kind);
    }

    @Test
    void usesPostgresqlIsExactlyTheThreeEndpointsWithTheirEvidence() {
        scan("quickcart-graph");
        JsonNode a = ask("uses", "POSTGRESQL");
        assertEquals(List.of("POST /api/orders", "GET /api/orders/{id}", "GET /api/products"), endpoints(a));
        for (JsonNode ans : a.get("answers")) assertEquals("CERTAIN", ans.get("certainty").asText());

        String repoExtends = "repository-extends " + SRC + "repository/ProductRepository.java:"
                + lineOf(SRC + "repository/ProductRepository.java", "extends JpaRepository");
        JsonNode products = a.get("answers").get(2);
        assertEquals(List.of("Endpoint:GET /api/products com.quickcart.api.ProductController.list", "HANDLED_BY",
                "Method:com.quickcart.api.ProductController.list()", "CALLS",
                "Method:com.quickcart.service.ProductService.listProducts()", "CALLS",
                "Method:com.quickcart.repository.ProductRepository.findAll(..)", "USES", "Datastore:POSTGRESQL"), keys(products));
        assertEquals(List.of("handler-mapping " + SRC + "api/ProductController.java:"
                + lineOf(SRC + "api/ProductController.java", "@GetMapping")), evidence(products, 1));
        assertEquals(List.of("call-field " + SRC + "api/ProductController.java:"
                + lineOf(SRC + "api/ProductController.java", "productService.listProducts()")), evidence(products, 3));
        assertEquals(List.of("call-repository " + SRC + "service/ProductService.java:"
                + lineOf(SRC + "service/ProductService.java", "productRepository.findAll()")), evidence(products, 5));
        assertEquals(List.of("service-table pom.xml:" + dependencyLine("POSTGRESQL"), repoExtends), evidence(products, 7));

        JsonNode byId = a.get("answers").get(1);
        assertEquals("Method:com.quickcart.repository.OrderRepository.findById(..)", keys(byId).get(6));
        assertEquals(List.of("call-repository " + SRC + "service/OrderService.java:"
                + lineOf(SRC + "service/OrderService.java", "orderRepository.findById")), evidence(byId, 5));
        JsonNode post = a.get("answers").get(0);
        assertEquals("Method:com.quickcart.repository.OrderRepository.save(..)", keys(post).get(6));
        assertEquals(List.of("handler-mapping " + SRC + "api/OrderController.java:"
                + lineOf(SRC + "api/OrderController.java", "@PostMapping")), evidence(post, 1));
    }

    @Test
    void usesRedisIsOnlyTheProductList() {
        scan("quickcart-graph");
        JsonNode a = ask("uses", "REDIS");
        assertEquals(List.of("GET /api/products"), endpoints(a));
        JsonNode ans = a.get("answers").get(0);
        String file = SRC + "service/ProductService.java";
        assertEquals(List.of("redis-template " + file + ":" + lineOf(file, "cache.opsForValue().get"),
                "redis-template " + file + ":" + lineOf(file, "cache.opsForValue().set")), evidence(ans, 5));
        assertEquals(List.of("service-table pom.xml:" + dependencyLine("REDIS")), evidence(ans, 6), "the Datastore node");
    }

    @Test
    void stripeAndItsKeyAreOnlyPlacingAnOrder() {
        scan("quickcart-graph");
        assertEquals(List.of("POST /api/orders"), endpoints(ask("uses", "STRIPE")));
        JsonNode needs = ask("needs", "STRIPE_KEY");
        assertEquals(List.of("POST /api/orders"), endpoints(needs));
        String file = SRC + "service/PaymentService.java";
        JsonNode ans = needs.get("answers").get(0);
        assertEquals(List.of("value-annotation " + file + ":" + lineOf(file, "@Value(\"${STRIPE_KEY}\")"),
                "field-read " + file + ":" + lineOf(file, "Stripe.apiKey = stripeKey")), evidence(ans, 7));
        assertEquals(endpoints(ask("needs", "STRIPE_KEY")), endpoints(ask("impacted-by", "STRIPE_KEY")));
    }

    @Test
    void tracePlaceOrderReachesExactlyItsMethodsStoresAndSettings() {
        scan("quickcart-graph");
        JsonNode t = ask("trace", "POST", "/api/orders");
        List<String> targets = new ArrayList<>();
        t.get("answers").forEach(a -> targets.add(a.get("target").get("key").asText()));
        assertEquals(List.of(
                "Method:com.quickcart.api.OrderController.placeOrder(OrderRequest)",
                "Method:com.quickcart.repository.OrderRepository.save(..)",
                "Method:com.quickcart.service.OrderService.placeOrder(OrderRequest)",
                "Method:com.quickcart.service.PaymentService.charge(Order)",
                "Datastore:POSTGRESQL",
                "ExternalService:STRIPE",
                "Setting:STRIPE_KEY"), targets);
    }

    @Test
    void factsDescribeACompleteGraph() {
        scan("quickcart-graph");
        JsonNode g = scanned.json().get("graph");
        assertTrue(g.get("complete").asBoolean());
        assertEquals("graph.rl", g.get("file").asText());
        assertEquals(6, g.get("unresolvedCalls").asInt(), "chained calls on call results");
        assertTrue(ask("uses", "REDIS").get("graph").get("complete").asBoolean());
    }

    @Test
    void interfaceOverloadVarAndCycleCases() {
        scan("graph-cases");
        try (Database db = Database.openReadOnly(graph.toString()); Database.Connection c = db.connect()) {
            assertEquals(List.of(
                    List.of("com.cases.FakeGateway.authorize(long)", "POSSIBLE", "call-implementation"),
                    List.of("com.cases.StripeGateway.authorize(long)", "POSSIBLE", "call-implementation")),
                    c.query("MATCH (:Method {fqn: 'com.cases.CheckoutService.pay(long)'})-[e:CALLS]->(m) "
                            + "RETURN m.fqn, e.certainty, e.rule ORDER BY m.fqn").rows());
            assertEquals(List.of(
                    List.of("com.cases.Finder.find(Long)", "POSSIBLE", "call-overload"),
                    List.of("com.cases.Finder.find(String)", "POSSIBLE", "call-overload")),
                    c.query("MATCH (:Method {fqn: 'com.cases.CasesController.lookup()'})-[e:CALLS]->(m) "
                            + "RETURN m.fqn, e.certainty, e.rule ORDER BY m.fqn").rows());
            assertEquals(List.of(List.of(0L)),
                    c.query("MATCH (:Method {fqn: 'com.cases.CasesController.viaVar()'})-[e:CALLS]->() RETURN count(e)").rows());
        }
        assertEquals(1, scanned.json().get("graph").get("unresolvedCalls").asInt(), "the var receiver");

        JsonNode stripe = ask("uses", "STRIPE");
        assertEquals(List.of("POST /cases/pay"), endpoints(stripe));
        assertEquals("POSSIBLE", stripe.get("answers").get(0).get("certainty").asText());
        JsonNode http = ask("uses", "HTTP_OUT");
        assertEquals(List.of("GET /cases/lookup"), endpoints(http), "the var call adds no path");
        assertEquals("POSSIBLE", http.get("answers").get(0).get("certainty").asText());
        assertEquals(List.of("GET /cases/cycle"), endpoints(ask("needs", "CYCLE_FLAG")), "the A->B->A cycle terminates");
    }

    @Test
    void asyncAndEventListenersMakeTheGraphIncomplete() {
        repo = Fixtures.load("quickcart-graph", tmp);
        Fixtures.write(repo, SRC + "service/Mailer.java", """
                package com.quickcart.service;
                import org.springframework.scheduling.annotation.Async;
                public class Mailer { @Async public void send() { } }
                """);
        Fixtures.write(repo, SRC + "service/OrderEvents.java", """
                package com.quickcart.service;
                import org.springframework.context.event.EventListener;
                public class OrderEvents { @EventListener public void on(Object e) { } }
                """);
        rescan();
        assertTrue(scanned.hasWarning("GRAPH_NOT_COVERED", SRC + "service/Mailer.java"));
        assertTrue(scanned.hasWarning("GRAPH_NOT_COVERED", SRC + "service/OrderEvents.java"));
        assertFalse(scanned.json().get("graph").get("complete").asBoolean());
        assertFalse(ask("uses", "POSTGRESQL").get("graph").get("complete").asBoolean());
    }

    @Test
    void rebuildDropsARemovedCall() throws IOException {
        scan("quickcart-graph");
        assertEquals(List.of("POST /api/orders"), endpoints(ask("uses", "STRIPE")));
        Path svc = repo.resolve(SRC + "service/OrderService.java");
        String text = Files.readString(svc);
        assertTrue(text.contains("paymentService.charge(saved);"));
        Files.writeString(svc, text.replace("        paymentService.charge(saved);\n", ""));
        rescan();
        assertEquals(List.of(), endpoints(ask("uses", "STRIPE")));
        assertEquals(List.of(), endpoints(ask("needs", "STRIPE_KEY")));
        try (Database db = Database.openReadOnly(graph.toString()); Database.Connection c = db.connect()) {
            assertEquals(List.of(List.of(0L)), c.query("MATCH (:Method {fqn: 'com.quickcart.service.OrderService.placeOrder(OrderRequest)'})"
                    + "-[e:CALLS]->(:Method {fqn: 'com.quickcart.service.PaymentService.charge(Order)'}) RETURN count(e)").rows());
        }
    }

    @Test
    void askIsByteIdenticalAcrossRunsAndRescans() {
        scan("quickcart-graph");
        List<String[]> questions = List.of(new String[] {"uses", "POSTGRESQL"}, new String[] {"uses", "REDIS"},
                new String[] {"needs", "STRIPE_KEY"}, new String[] {"trace", "POST", "/api/orders"});
        List<byte[]> first = new ArrayList<>();
        for (String[] q : questions) {
            byte[] a = askBytes(q);
            assertArrayEquals(a, askBytes(q));
            first.add(a);
        }
        rescan();
        for (int i = 0; i < questions.size(); i++) assertArrayEquals(first.get(i), askBytes(questions.get(i)));
    }

    /** [SEC] A canary in a source file never reaches the graph, facts.json, stdout or stderr (real process). */
    @Test
    void canaryInSourceNeverLeaks() throws Exception {
        String canary = "SECRET-CANARY-" + UUID.randomUUID();
        repo = Fixtures.load("quickcart-graph", tmp);
        Path pay = repo.resolve(SRC + "service/PaymentService.java");
        Files.writeString(pay, Files.readString(pay).replace("__CANARY__", canary));
        assertTrue(Files.readString(pay).contains(canary));
        Path out = Files.createDirectories(tmp.resolve("proc"));
        Path facts = out.resolve("facts.json");
        graph = out.resolve("graph.rl");

        StringBuilder everything = new StringBuilder();
        everything.append(run("scan", repo.toString(), "--out", facts.toString(), "--graph", graph.toString()));
        for (String[] q : List.of(new String[] {"uses", "POSTGRESQL"}, new String[] {"uses", "STRIPE"},
                new String[] {"needs", "STRIPE_KEY"}, new String[] {"trace", "POST", "/api/orders"},
                new String[] {"impacted-by", "REDIS"})) {
            List<String> args = new ArrayList<>(List.of("ask", graph.toString()));
            args.addAll(List.of(q));
            everything.append(run(args.toArray(String[]::new)));
        }
        everything.append(Files.readString(facts));
        assertFalse(everything.toString().contains(canary), "canary in facts, stdout or stderr");
        byte[] raw = Files.readAllBytes(graph);
        assertFalse(new String(raw, StandardCharsets.ISO_8859_1).contains(canary), "canary in the graph file bytes");
        try (Database db = Database.openReadOnly(graph.toString()); Database.Connection c = db.connect()) {
            String nodes = c.query("MATCH (n) RETURN properties(n)").rows().toString();
            String edges = c.query("MATCH ()-[e]->() RETURN properties(e)").rows().toString();
            assertFalse(nodes.contains(canary) || edges.contains(canary), "canary in graph properties");
            assertTrue(nodes.contains("STRIPE_KEY"), "the graph was really read");
        }
    }

    /** Runs the runner in a separate JVM and returns its stdout + stderr. */
    private static String run(String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-D" + RelateNative.DIR_PROPERTY + "=" + System.getProperty(RelateNative.DIR_PROPERTY),
                "-cp", System.getProperty("java.class.path"), "com.proofix.runner.Main"));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        byte[] output = p.getInputStream().readAllBytes();
        assertTrue(p.waitFor(120, TimeUnit.SECONDS));
        String s = new String(output, StandardCharsets.UTF_8);
        assertEquals(0, p.exitValue(), s);
        return s;
    }
}
