package com.proofix.runner.graph;

import com.proofix.runner.config.spring.SpringConfigFacts;
import com.proofix.runner.facts.model.Fact;
import com.proofix.runner.facts.model.FactEntry;
import com.proofix.runner.facts.model.FactEvidence;
import com.proofix.runner.facts.model.FactStatus;
import com.proofix.runner.graph.GraphModel.Node;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The HikariCP ConnectionPool node and its POOLS edges (scan side, Build 2B-1b-3). */
class ConnectionPoolGraphTest {

    private final List<FactEntry> facts = new ArrayList<>();
    static final String POOL = "ConnectionPool:HikariCP";

    private void dependency(String gav, int line) {
        facts.add(new Fact("dependency", gav, FactStatus.KNOWN, Fact.VERIFIED, "api", null, null,
                List.of(new FactEvidence("maven-dependency", "api/pom.xml", line, "abc", "pomsha")), null, null, null));
    }

    private void service(String kind, int line) {
        facts.add(new Fact("service", kind, FactStatus.KNOWN, Fact.VERIFIED, "api", null, null,
                List.of(new FactEvidence("service-table", "api/pom.xml", line, "abc", "pomsha")), null, null, null));
    }

    private void config(String key, String profile, String value, FactStatus status, int line) {
        String file = "default".equals(profile) ? "application.properties" : "application-" + profile + ".properties";
        facts.add(new Fact(key, value, status, Fact.VERIFIED, "api", profile, null,
                List.of(new FactEvidence("spring-config", "api/src/main/resources/" + file, line, "abc", "cfgsha")), null, null,
                status == FactStatus.UNRESOLVED ? "set by environment variable POOL" : null));
    }

    private GraphModel build() {
        return GraphBuilder.build(new GraphBuilder.Input(List.of(), List.of(), facts, Map.of("api", "."), "abc", true, List.of()));
    }

    private static Node pool(GraphModel g) {
        return g.nodes().stream().filter(n -> n.key().equals(POOL)).findFirst().orElse(null);
    }

    private static List<String> pools(GraphModel g) {
        return g.edges().stream().filter(e -> e.type().equals("POOLS")).map(e -> e.from() + " -> " + e.to() + " " + e.certainty()).toList();
    }

    @Test
    void theDefaultPoolIsStatedAsALibraryDefault() {
        dependency("org.springframework.boot:spring-boot-starter-data-jpa", 20);
        service("POSTGRESQL", 30);
        GraphModel g = build();
        Node n = pool(g);
        assertEquals("ConnectionPool", n.label());
        assertEquals(Map.of("kind", "HikariCP", "maxSize", 10, "maxSizeSource", "default"), n.props());
        assertEquals("spring-boot-default-pool", n.rule());
        assertEquals(List.of("hikaricp-library-default", "spring-boot-default-pool"),
                n.evidence().stream().map(FactEvidence::rule).sorted().toList());
        assertTrue(n.evidence().stream().allMatch(e -> e.path().equals("api/pom.xml") && e.line() == 20));
        assertEquals(List.of(POOL + " -> Datastore:POSTGRESQL CERTAIN"), pools(g));
        var edge = g.edges().stream().filter(e -> e.type().equals("POOLS")).findFirst().orElseThrow();
        assertEquals("pool-serves", edge.rule());
        assertEquals(List.of(20, 30), edge.evidence().stream().map(FactEvidence::line).sorted().toList());
    }

    @Test
    void aConfiguredSizeComesFromTheConfigFact() {
        dependency("com.zaxxer:HikariCP:7.0.2", 21);
        service("MYSQL", 30);
        config(SpringConfigFacts.HIKARI_MAX_POOL, "default", "25", FactStatus.KNOWN, 7);
        Node n = pool(build());
        assertEquals(Map.of("kind", "HikariCP", "maxSize", 25, "maxSizeSource", "configured"), n.props());
        assertEquals("hikaricp-dependency", n.rule());
        assertTrue(n.evidence().stream().anyMatch(e -> e.rule().equals("spring-config") && e.line() == 7));
        assertTrue(n.evidence().stream().noneMatch(e -> e.rule().equals("hikaricp-library-default")));
    }

    @Test
    void perProfileValuesFollowTheConfigFacts() {
        dependency("org.springframework.boot:spring-boot-starter-data-jpa", 20);
        service("H2", 30);
        service("POSTGRESQL", 31);
        config(SpringConfigFacts.HIKARI_MAX_POOL, "postgres", "40", FactStatus.KNOWN, 9);
        config(SpringConfigFacts.HIKARI_MAX_POOL, "test", "${POOL}", FactStatus.UNRESOLVED, 3);
        GraphModel g = build();
        Node n = pool(g);
        assertEquals(10, n.props().get("maxSize"), "the default profile has no value: the library default");
        assertEquals("default", n.props().get("maxSizeSource"));
        assertEquals("{\"postgres\":40,\"test\":null}", n.props().get("maxSizeByProfile"));
        assertEquals(List.of(POOL + " -> Datastore:H2 POSSIBLE", POOL + " -> Datastore:POSTGRESQL POSSIBLE"), pools(g));
    }

    @Test
    void aNonLiteralSizeIsUnresolvedNotInvented() {
        dependency("org.springframework.boot:spring-boot-starter-jdbc", 20);
        service("POSTGRESQL", 30);
        config(SpringConfigFacts.HIKARI_MAX_POOL, "default", null, FactStatus.UNRESOLVED, 4);
        Node n = pool(build());
        assertNull(n.props().get("maxSize"));
        assertEquals("unresolved", n.props().get("maxSizeSource"));
    }

    @Test
    void noPoolWithoutAJdbcDependencyOrARelationalDatastore() {
        service("POSTGRESQL", 30);
        assertNull(pool(build()), "a driver alone brings no pool");
        facts.clear();
        dependency("org.springframework.boot:spring-boot-starter-data-jpa", 20);
        service("MONGODB", 30);
        assertNull(pool(build()), "no relational datastore");
        facts.clear();
        dependency("org.springframework.boot:spring-boot-starter-webmvc", 20);
        service("H2", 30);
        GraphModel g = build();
        assertNull(pool(g));
        assertEquals(List.of(), pools(g));
    }

    @Test
    void anotherDataSourceTypeMeansNoHikariPool() {
        dependency("org.springframework.boot:spring-boot-starter-data-jpa", 20);
        service("POSTGRESQL", 30);
        config(SpringConfigFacts.DATASOURCE_TYPE, "default", "org.apache.commons.dbcp2.BasicDataSource", FactStatus.KNOWN, 5);
        assertNull(pool(build()));
        facts.removeIf(f -> f instanceof Fact x && x.name().equals(SpringConfigFacts.DATASOURCE_TYPE));
        config(SpringConfigFacts.DATASOURCE_TYPE, "default", "com.zaxxer.hikari.HikariDataSource", FactStatus.KNOWN, 5);
        assertFalse(pool(build()) == null, "naming Hikari itself keeps the pool");
    }
}
