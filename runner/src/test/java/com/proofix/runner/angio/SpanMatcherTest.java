package com.proofix.runner.angio;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.proofix.runner.angio.SpanMatcher.Catalog;
import com.proofix.runner.angio.SpanMatcher.EndpointRef;
import com.proofix.runner.angio.SpanMatcher.Match;
import com.proofix.runner.angio.SpanMatcher.MethodRef;
import com.proofix.runner.angio.SpanMatcher.Span;
import com.proofix.runner.angio.SpanMatcher.Target;
import org.junit.jupiter.api.Test;

import java.lang.reflect.RecordComponent;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SpanMatcherTest {

    static final Catalog CATALOG = new Catalog(
            new EndpointRef("Endpoint:POST /checkout", "POST", "/checkout"),
            List.of(new MethodRef("Method:shop.CheckoutService.checkout(long)", "shop.CheckoutService", "checkout"),
                    new MethodRef("Method:shop.CartItemRepository.findById(..)", "shop.CartItemRepository", "findById"),
                    new MethodRef("Method:shop.Pricing.price(int)", "shop.Pricing", "price"),
                    new MethodRef("Method:shop.Pricing.price(long)", "shop.Pricing", "price")),
            Set.of("H2", "POSTGRESQL"));

    static final SpanMatcher.Matcher M = new SpanMatcher.Matcher(CATALOG);

    static Span span(int kind, String ns, String fn, String fnName, String db) {
        return new Span("t", "s", "p", kind, 0, 10, null, null, null, ns, fn, fnName, db);
    }

    static Span server(String method, String route, String path) {
        return new Span("t", "s", null, SpanMatcher.KIND_SERVER, 0, 10, method, route, path, null, null, null, null);
    }

    @Test
    void serverSpanOfTheEndpointMatchesTheEndpoint() {
        assertEquals(new Match(Target.ENDPOINT, "Endpoint:POST /checkout", false, null), M.match(server("POST", "/checkout", null)));
        assertEquals(Target.ENDPOINT, M.match(server("post", null, "/checkout")).target(), "url.path when no route");
        assertEquals(Target.UNMATCHED, M.match(server("GET", "/checkout", null)).target());
        assertEquals("SERVER", M.match(server("POST", "/other", "/checkout")).unmatchedKind(), "route wins over path");
    }

    @Test
    void oldCodeAttributeNames() {
        Match m = M.match(span(1, "shop.CheckoutService", "checkout", null, null));
        assertEquals(new Match(Target.METHOD, "Method:shop.CheckoutService.checkout(long)", false, null), m);
    }

    @Test
    void newCodeAttributeNames() {
        assertEquals("Method:shop.CheckoutService.checkout(long)",
                M.match(span(1, null, null, "shop.CheckoutService.checkout", null)).key(), "pkg.Cls.method in code.function.name");
        assertEquals("Method:shop.CheckoutService.checkout(long)",
                M.match(span(1, "shop.CheckoutService", null, "checkout", null)).key(), "bare name next to code.namespace");
        assertEquals("Method:shop.CheckoutService.checkout(long)",
                M.match(span(1, "ignored.Old", "old", "shop.CheckoutService.checkout", null)).key(), "new name wins");
    }

    @Test
    void springDataSpanMatchesTheInheritedRepositoryMethod() {
        Match m = M.match(span(1, "shop.CartItemRepository", "findById", null, null));
        assertEquals("Method:shop.CartItemRepository.findById(..)", m.key());
        assertFalse(m.byName());
    }

    @Test
    void overloadsMatchByNameToTheFirstKey() {
        Match m = M.match(span(1, "shop.Pricing", "price", null, null));
        assertEquals(new Match(Target.METHOD, "Method:shop.Pricing.price(int)", true, null), m);
    }

    @Test
    void dbSpansMatchTheDatastoreByTheTable() {
        assertEquals(new Match(Target.DATASTORE, "Datastore:POSTGRESQL", false, null), M.match(span(3, null, null, null, "postgresql")));
        assertEquals("Datastore:H2", M.match(span(3, null, null, null, "H2")).key());
        assertEquals(new Match(Target.UNMATCHED, null, false, "CLIENT"), M.match(span(3, null, null, null, "cassandra")),
                "unknown system");
        assertEquals(Target.UNMATCHED, M.match(span(3, null, null, null, "mysql")).target(), "known system, no node in the graph");
        assertEquals(Target.UNMATCHED, M.match(span(3, "shop.CheckoutService", "checkout", null, "oracle")).target(),
                "a db span never falls through to a method");
    }

    @Test
    void everythingElseIsUnmatchedByKindOnly() {
        assertEquals(new Match(Target.UNMATCHED, null, false, "INTERNAL"), M.match(span(1, "shop.Unknown", "run", null, null)));
        assertEquals("CLIENT", M.match(span(3, null, null, null, null)).unmatchedKind());
        assertEquals("UNSPECIFIED", M.match(span(0, null, null, null, null)).unmatchedKind());
        assertEquals("INTERNAL", M.match(span(1, "shop.Checkout Service", "checkout", null, null)).unmatchedKind(), "unsafe class");
        assertEquals("INTERNAL", M.match(span(1, "shop.CheckoutService", "check-out", null, null)).unmatchedKind(), "unsafe name");
        assertNull(SpanMatcher.classAndMethod(span(1, null, "checkout", null, null)), "no class");
    }

    @Test
    void kindsByNumberAndName() throws Exception {
        ObjectMapper om = new ObjectMapper();
        assertEquals(3, SpanMatcher.kind(om.readTree("3")));
        assertEquals(5, SpanMatcher.kind(om.readTree("\"SPAN_KIND_CONSUMER\"")));
        assertEquals(0, SpanMatcher.kind(om.readTree("9")));
    }

    /** [SEC] A canary in every forbidden attribute (and the span name) never reaches the record. */
    @Test
    void forbiddenAttributesNeverReachTheRecord() throws Exception {
        String canary = "CANARY-7f3a91";
        String json = "{\"traceId\":\"aa\",\"spanId\":\"bb\",\"parentSpanId\":\"cc\",\"name\":\"SELECT " + canary + "\",\"kind\":3,"
                + "\"startTimeUnixNano\":\"100\",\"endTimeUnixNano\":\"250\",\"attributes\":["
                + "{\"key\":\"db.system\",\"value\":{\"stringValue\":\"postgresql\"}},"
                + "{\"key\":\"db.statement\",\"value\":{\"stringValue\":\"select * from users where pw='" + canary + "'\"}},"
                + "{\"key\":\"db.query.text\",\"value\":{\"stringValue\":\"" + canary + "\"}},"
                + "{\"key\":\"server.address\",\"value\":{\"stringValue\":\"db-" + canary + ".internal\"}},"
                + "{\"key\":\"db.connection_string\",\"value\":{\"stringValue\":\"postgresql://" + canary + "\"}},"
                + "{\"key\":\"db.user\",\"value\":{\"stringValue\":\"" + canary + "\"}},"
                + "{\"key\":\"process.command_line\",\"value\":{\"stringValue\":\"java -Dpw=" + canary + "\"}},"
                + "{\"key\":\"code.namespace\",\"value\":{\"intValue\":\"7\"}}]}";
        Span s = SpanMatcher.read(new ObjectMapper().readTree(json));
        assertEquals(new Span("aa", "bb", "cc", 3, 100, 250, null, null, null, null, null, null, "postgresql"), s);
        assertFalse(s.toString().contains(canary), s.toString());
        // the record has exactly the allowlisted components
        List<String> names = java.util.Arrays.stream(Span.class.getRecordComponents()).map(RecordComponent::getName).toList();
        assertEquals(List.of("traceId", "spanId", "parentId", "kind", "startNanos", "endNanos", "httpMethod", "httpRoute",
                "urlPath", "codeNamespace", "codeFunction", "codeFunctionName", "dbSystem"), names);
        assertTrue(s.durationNanos() == 150);
    }

    @Test
    void thePoolsGetConnectionMatchesTheConnectionPoolOnlyWhenTheGraphHasIt() {
        Span get = span(1, "com.zaxxer.hikari.HikariDataSource", "getConnection", null, null);
        SpanMatcher.Matcher withPool = new SpanMatcher.Matcher(new Catalog(CATALOG.endpoint(), CATALOG.methods(),
                CATALOG.datastoreKinds(), Set.of("HikariCP")));
        assertEquals(new Match(Target.POOL, "ConnectionPool:HikariCP", false, null), withPool.match(get));
        assertEquals(Target.POOL, withPool.match(span(1, null, null, "com.zaxxer.hikari.HikariDataSource.getConnection", null)).target(),
                "new attribute names");
        assertEquals(Target.UNMATCHED, withPool.match(span(1, "com.zaxxer.hikari.HikariDataSource", "close", null, null)).target());
        assertEquals(new Match(Target.UNMATCHED, null, false, "INTERNAL"), M.match(get), "a graph without a pool node");
    }
}
