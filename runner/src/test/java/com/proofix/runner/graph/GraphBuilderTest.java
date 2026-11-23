package com.proofix.runner.graph;

import com.proofix.runner.facts.model.Endpoint;
import com.proofix.runner.facts.model.EnvVarFact;
import com.proofix.runner.facts.model.Fact;
import com.proofix.runner.facts.model.FactEntry;
import com.proofix.runner.facts.model.FactEvidence;
import com.proofix.runner.facts.model.FactStatus;
import com.proofix.runner.graph.GraphModel.Edge;
import com.proofix.runner.graph.GraphModel.Node;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GraphBuilderTest {

    private final List<SourceUnit> units = new ArrayList<>();
    private final List<FactEntry> facts = new ArrayList<>();
    private final List<Endpoint> endpoints = new ArrayList<>();

    private void src(String path, String text) {
        units.add(new SourceUnit(path, "sha-" + path, "api", ".", GraphSummarizerTest.summarize(text)));
    }

    private void service(String kind, int line) {
        facts.add(new Fact("service", kind, FactStatus.KNOWN, Fact.VERIFIED, "api", null, null,
                List.of(new FactEvidence("service-table", "api/pom.xml", line, null, "pomsha")), null, null, null));
    }

    private void env(String name) {
        facts.add(new EnvVarFact(EnvVarFact.PREFIX + name, true, null,
                List.of(new FactEvidence("value-annotation", "P.java", 3, null, "x"))));
    }

    private void endpoint(String method, String path, String handler, int line) {
        endpoints.add(new Endpoint(method, path, List.of(), handler, "api",
                path == null ? FactStatus.UNRESOLVED : FactStatus.KNOWN, path == null ? "path not literal" : null,
                path == null ? "BASE" : null, List.of(new FactEvidence("handler-mapping", "C.java", line, null, "c"))));
    }

    private GraphModel build() {
        return GraphBuilder.build(new GraphBuilder.Input(units, endpoints, facts, Map.of("api", "."), "abc", true, List.of()));
    }

    private static List<String> edges(GraphModel g, String type) {
        return g.edges().stream().filter(e -> e.type().equals(type))
                .map(e -> e.from() + " -> " + e.to() + (e.certainty() == null ? "" : " " + e.certainty())).toList();
    }

    private void architecture() {
        src("C.java", """
                package p;
                class OrderController {
                    private OrderService orders;
                    @GetMapping("/{id}")
                    Order get(Long id) { return orders.find(id); }
                }
                """);
        src("S.java", """
                package p;
                import org.springframework.data.redis.core.StringRedisTemplate;
                class OrderService {
                    private OrderRepository repo;
                    private StringRedisTemplate cache;
                    private PaymentService payments;
                    Order find(Long id) { cache.opsForValue(); return repo.findById(id).orElseThrow(); }
                    void place(Order o) { repo.save(o); payments.charge(o); }
                }
                """);
        src("R.java", """
                package p;
                import org.springframework.data.jpa.repository.JpaRepository;
                interface OrderRepository extends JpaRepository<Order, Long> {}
                """);
        src("P.java", """
                package p;
                import com.stripe.model.PaymentIntent;
                class PaymentService {
                    @Value("${STRIPE_KEY:sk_canary_default_42}") private String key;
                    void charge(Order o) { use(key); PaymentIntent.create(null); }
                    void use(String k) {}
                }
                """);
        service("POSTGRESQL", 20);
        env("STRIPE_KEY");
        endpoint("GET", "/api/orders/{id}", "p.OrderController.get", 4);
    }

    @Test
    void architectureBecomesNodesAndEdges() {
        architecture();
        GraphModel g = build();
        assertEquals(List.of("Endpoint:GET /api/orders/{id} p.OrderController.get -> Method:p.OrderController.get(Long)"),
                edges(g, "HANDLED_BY"));
        assertEquals(List.of(
                "Method:p.OrderController.get(Long) -> Method:p.OrderService.find(Long) CERTAIN",
                "Method:p.OrderService.find(Long) -> Method:p.OrderRepository.findById(..) CERTAIN",
                "Method:p.OrderService.place(Order) -> Method:p.OrderRepository.save(..) CERTAIN",
                "Method:p.OrderService.place(Order) -> Method:p.PaymentService.charge(Order) CERTAIN",
                "Method:p.PaymentService.charge(Order) -> Method:p.PaymentService.use(String) CERTAIN"),
                edges(g, "CALLS"));
        assertEquals(List.of(
                "Method:p.OrderRepository.findById(..) -> Datastore:POSTGRESQL CERTAIN",
                "Method:p.OrderRepository.save(..) -> Datastore:POSTGRESQL CERTAIN",
                "Method:p.OrderService.find(Long) -> Datastore:REDIS CERTAIN",
                "Method:p.PaymentService.charge(Order) -> ExternalService:STRIPE CERTAIN"),
                edges(g, "USES"));
        assertEquals(List.of("Method:p.PaymentService.charge(Order) -> Setting:STRIPE_KEY"), edges(g, "NEEDS"));
        assertTrue(g.complete());
        // find(): orElseThrow() on a call result is unresolved; opsForValue/findById are not
        assertEquals(1, g.unresolvedCalls());
    }

    @Test
    void everyNodeAndEdgeCarriesRuleAndEvidence() {
        architecture();
        GraphModel g = build();
        for (Node n : g.nodes()) {
            assertFalse(n.rule() == null || n.evidence().isEmpty(), n.key());
        }
        for (Edge e : g.edges()) {
            assertFalse(e.rule() == null || e.evidence().isEmpty(), e.from() + "->" + e.to());
        }
        Edge repoUses = g.edges().stream().filter(e -> e.from().endsWith("findById(..)")).findFirst().orElseThrow();
        assertEquals(List.of("R.java:3:repository-extends", "api/pom.xml:20:service-table"),
                repoUses.evidence().stream().map(v -> v.path() + ":" + v.line() + ":" + v.rule()).toList());
        Edge needs = g.edges().stream().filter(e -> e.type().equals("NEEDS")).findFirst().orElseThrow();
        assertEquals(List.of("P.java:4:value-annotation", "P.java:5:field-read"),
                needs.evidence().stream().map(v -> v.path() + ":" + v.line() + ":" + v.rule()).toList());
        Node method = g.nodes().stream().filter(n -> n.key().equals("Method:p.OrderService.find(Long)")).findFirst().orElseThrow();
        assertEquals(Map.of("fqn", "p.OrderService.find(Long)", "name", "find", "class", "p.OrderService",
                "file", "S.java", "line", 7), method.props());
        assertEquals("abc", method.evidence().get(0).commitSha());
        assertFalse(g.toString().contains("sk_canary_default_42"));
    }

    @Test
    void noRelationalDatastoreWarnsAndUsesNothing() {
        src("R.java", "package p;\nimport org.springframework.data.repository.CrudRepository;\ninterface R extends CrudRepository<X, Long> { X findByName(String n); }");
        GraphModel g = build();
        assertEquals(List.of(), edges(g, "USES"));
        assertEquals(1, g.warnings().size());
        assertEquals("GRAPH_DATASTORE_UNKNOWN", g.warnings().get(0).code());
        assertEquals(3, g.warnings().get(0).line());
    }

    @Test
    void severalRelationalDatastoresArePossible() {
        src("R.java", "package p; import org.springframework.data.repository.CrudRepository; interface R extends CrudRepository<X, Long> { X findByName(String n); }");
        service("POSTGRESQL", 10);
        service("MYSQL", 11);
        service("REDIS", 12);
        assertEquals(List.of("Method:p.R.findByName(String) -> Datastore:MYSQL POSSIBLE",
                "Method:p.R.findByName(String) -> Datastore:POSTGRESQL POSSIBLE"), edges(build(), "USES"));
    }

    @Test
    void h2IsARelationalDatastore() {
        src("R.java", "package p; import org.springframework.data.jpa.repository.JpaRepository; interface R extends JpaRepository<X, Long> { X findByName(String n); }");
        service("H2", 10);
        GraphModel g = build();
        assertEquals(List.of("Method:p.R.findByName(String) -> Datastore:H2 CERTAIN"), edges(g, "USES"));
        assertTrue(g.nodes().stream().anyMatch(n -> n.key().equals("Datastore:H2") && n.label().equals("Datastore")));
        assertTrue(g.warnings().isEmpty());
    }

    @Test
    void mongoRepositoryUsesMongodbEvenWithoutAFact() {
        src("R.java", "package p; import org.springframework.data.mongodb.repository.MongoRepository; interface R extends MongoRepository<X, String> { X findByName(String n); }");
        service("POSTGRESQL", 10);
        GraphModel g = build();
        assertEquals(List.of("Method:p.R.findByName(String) -> Datastore:MONGODB CERTAIN"), edges(g, "USES"));
        assertTrue(g.nodes().stream().anyMatch(n -> n.key().equals("Datastore:MONGODB")));
    }

    @Test
    void cyclesAreStored() {
        src("A.java", "package p; class A { B b; void a() { b.b(); } }");
        src("B.java", "package p; class B { A a; void b() { a.a(); } }");
        assertEquals(List.of("Method:p.A.a() -> Method:p.B.b() CERTAIN", "Method:p.B.b() -> Method:p.A.a() CERTAIN"),
                edges(build(), "CALLS"));
    }

    @Test
    void varReceiversAreCountedNotLinked() {
        src("A.java", "package p; class A { void a() { var b = new B(); b.b(); b.b(); } }");
        src("B.java", "package p; class B { void b() {} }");
        GraphModel g = build();
        assertEquals(List.of(), edges(g, "CALLS"));
        assertEquals(2, g.unresolvedCalls());
    }

    @Test
    void repeatedCallsMergeIntoOneEdgeWithAllLines() {
        src("A.java", "package p;\nclass A { B b;\n void a() { b.b();\n b.b(); } }");
        src("B.java", "package p; class B { void b() {} }");
        Edge e = build().edges().get(0);
        assertEquals(List.of(3, 4), e.evidence().stream().map(FactEvidence::line).toList());
    }

    @Test
    void unresolvedEndpointGetsANodeWithNullPath() {
        src("C.java", "package p;\nclass C {\n @GetMapping(BASE)\n void x() {}\n}");
        endpoint("GET", null, "p.C.x", 3);
        GraphModel g = build();
        Node ep = g.nodes().stream().filter(n -> n.label().equals("Endpoint")).findFirst().orElseThrow();
        assertNull(ep.props().get("path"));
        assertEquals("UNRESOLVED", ep.props().get("status"));
        assertEquals(1, edges(g, "HANDLED_BY").size());
    }

    @Test
    void handlerIsTheMethodAtTheMappingLine() {
        src("C.java", "package p;\nclass C {\n void x(int a) {}\n @GetMapping\n void x() {}\n}");
        endpoint("GET", "/x", "p.C.x", 4);
        assertEquals(List.of("Endpoint:GET /x p.C.x -> Method:p.C.x()"), edges(build(), "HANDLED_BY"));
    }

    @Test
    void getenvAndUnknownEnvNames() {
        src("A.java", "package p;\nclass A {\n void a() { System.getenv(\"DB_URL\"); System.getenv(\"NOT_A_FACT\"); }\n}");
        env("DB_URL");
        assertEquals(List.of("Method:p.A.a() -> Setting:DB_URL"), edges(build(), "NEEDS"));
    }
}
