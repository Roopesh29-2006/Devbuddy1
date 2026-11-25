package com.proofix.runner.graph.store;

import com.proofix.runner.graph.Certainty;
import com.proofix.runner.graph.GraphBuilder;
import com.proofix.runner.graph.GraphModel;
import com.proofix.runner.graph.GraphModel.Edge;
import com.proofix.runner.graph.GraphModel.Node;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.proofix.runner.graph.store.GraphStoreTest.ev;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DyeAimTest {

    @TempDir
    Path tmp;

    private final List<Node> nodes = new ArrayList<>();
    private final List<Edge> edges = new ArrayList<>();

    private String method(String cls, String name, String params) {
        String fqn = cls + "." + name + "(" + params + ")";
        Map<String, Object> p = new HashMap<>();
        p.put("fqn", fqn);
        p.put("name", name);
        p.put("class", cls);
        p.put("file", "X.java");
        p.put("line", 1);
        nodes.add(new Node(GraphModel.methodKey(fqn), GraphModel.METHOD, p, "method-declaration", List.of(ev("X.java", 1))));
        return GraphModel.methodKey(fqn);
    }

    private String endpoint(String method, String path, String handlerKey) {
        Map<String, Object> ep = new HashMap<>();
        ep.put("method", method);
        ep.put("path", path);
        ep.put("handler", "h");
        ep.put("status", "KNOWN");
        String key = "Endpoint:" + method + " " + path + " " + handlerKey;
        nodes.add(new Node(key, GraphModel.ENDPOINT, ep, "endpoint-fact", List.of(ev("X.java", 1))));
        edges.add(new Edge("HANDLED_BY", key, handlerKey, null, "handler-mapping", List.of(ev("X.java", 1))));
        return key;
    }

    private void call(String from, String to) {
        edges.add(new Edge("CALLS", from, to, Certainty.CERTAIN, "call", List.of(ev("X.java", 1))));
    }

    private Path write() throws Exception {
        Path g = tmp.resolve("g.rl");
        GraphStore.write(new GraphModel(nodes, edges, 0, true, List.of()), g);
        return g;
    }

    @Test
    void collectsReachableMethodsGroupedByClassWithOverloadsMerged() throws Exception {
        String handler = method("shop.web.CheckoutController", "checkout", "Request");
        String service = method("shop.CheckoutService", "checkout", "Long");
        String find1 = method("shop.CartItemRepository", "findById", "..");
        String total1 = method("shop.CheckoutService", "total", "List");
        String total2 = method("shop.CheckoutService", "total", "List,int");
        String unrelated = method("shop.AdminService", "purge", "");
        endpoint("POST", "/checkout", handler);
        call(handler, service);
        call(service, find1);
        call(service, total1);
        call(service, total2);
        call(total2, service); // a cycle
        call(unrelated, find1);
        Path g = write();

        DyeAim.Aim aim = DyeAim.aim(g, "post", "/checkout");
        assertEquals("shop.CartItemRepository[findById];shop.CheckoutService[checkout,total];"
                + "shop.web.CheckoutController[checkout]", aim.includeSetting());
        assertEquals(4, aim.methodCount());
        assertEquals("POST", aim.method());
        assertFalse(aim.depthLimitReached());
        assertTrue(aim.skippedAccessors().isEmpty());
    }

    @Test
    void plainAccessorsAreLeftOutAndReported() throws Exception {
        String handler = method("shop.C", "checkout", "");
        String getQty = method("shop.Item", "getQuantity", "");
        String isOpen = method("shop.Cart", "isOpen", "");
        String getWithArg = method("shop.Item", "getPrice", "Currency");
        String getterNoArg = method("shop.Item", "getPrice", "");
        String getaway = method("shop.Item", "getaway", "");
        String only = method("shop.Dto", "getId", "");
        endpoint("GET", "/a", handler);
        for (String m : List.of(getQty, isOpen, getWithArg, getterNoArg, getaway, only)) call(handler, m);
        DyeAim.Aim aim = DyeAim.aim(write(), "GET", "/a");
        // getPrice has an overload with an argument, so it stays; getaway is not getter-shaped
        assertEquals("shop.C[checkout];shop.Item[getPrice,getaway]", aim.includeSetting());
        assertEquals(List.of("shop.Cart.isOpen", "shop.Dto.getId", "shop.Item.getQuantity"),
                List.copyOf(aim.skippedAccessors()));
    }

    @Test
    void followsTheSameDepthLimitAsAsk() throws Exception {
        String prev = method("p.C", "m0", "");
        endpoint("GET", "/deep", prev);
        for (int i = 1; i <= GraphBuilder.MAX_DEPTH + 1; i++) {
            String next = method("p.C", "m" + i, "");
            call(prev, next);
            prev = next;
        }
        DyeAim.Aim aim = DyeAim.aim(write(), "GET", "/deep");
        // HANDLED_BY + 25 CALLS = 26 hops reaches m0..m25; m26 is beyond
        assertEquals(GraphBuilder.MAX_DEPTH + 1, aim.methodCount());
        assertTrue(aim.methodsByClass().get("p.C").contains("m" + GraphBuilder.MAX_DEPTH));
        assertFalse(aim.methodsByClass().get("p.C").contains("m" + (GraphBuilder.MAX_DEPTH + 1)));
    }

    @Test
    void unknownEndpointIsAClearError() throws Exception {
        endpoint("POST", "/checkout", method("p.C", "a", ""));
        Path g = write();
        DyeAim.AimException e = assertThrows(DyeAim.AimException.class, () -> DyeAim.aim(g, "GET", "/checkout"));
        assertEquals("endpoint GET /checkout is not in the graph", e.getMessage());
    }

    @Test
    void unsafeNamesAreRefused() throws Exception {
        String h = method("p.C", "a", "");
        endpoint("GET", "/x", h);
        call(h, method("p.C];evil.Cls[run", "b", ""));
        Path g = write();
        DyeAim.AimException e = assertThrows(DyeAim.AimException.class, () -> DyeAim.aim(g, "GET", "/x"));
        assertEquals("a reachable method has a name the agent setting cannot hold safely", e.getMessage());
    }

    @Test
    void identifierRules() {
        assertTrue(DyeAim.isQualifiedName("com.x.Outer$Inner"));
        assertTrue(DyeAim.isIdentifier("findById"));
        for (String bad : List.of("", "a b", "a,b", "a[b", "1a", "$x", "a;b", "café")) {
            assertFalse(DyeAim.isIdentifier(bad), bad);
        }
        for (String bad : List.of("a..b", ".a", "a.", "a.1b")) {
            assertFalse(DyeAim.isQualifiedName(bad), bad);
        }
    }

    @Test
    void missingGraphIsAStoreError() {
        assertThrows(GraphStore.GraphStoreException.class, () -> DyeAim.aim(tmp.resolve("none.rl"), "GET", "/x"));
    }

    @Test
    void theHikariPoolIsDyedOnlyWhenTheGraphHasThePoolNode() throws Exception {
        String handler = method("shop.CheckoutController", "checkout", "Request");
        endpoint("POST", "/checkout", handler);
        DyeAim.Aim without = DyeAim.aim(write(), "POST", "/checkout");
        assertEquals("shop.CheckoutController[checkout]", without.includeSetting());

        Map<String, Object> p = new HashMap<>();
        p.put("kind", "HikariCP");
        p.put("maxSize", 10);
        p.put("maxSizeSource", "default");
        nodes.add(new Node("ConnectionPool:HikariCP", GraphModel.CONNECTION_POOL, p, "spring-boot-default-pool",
                List.of(ev("pom.xml", 3))));
        Files.delete(tmp.resolve("g.rl"));
        DyeAim.Aim with = DyeAim.aim(write(), "POST", "/checkout");
        assertEquals("com.zaxxer.hikari.HikariDataSource[getConnection];shop.CheckoutController[checkout]", with.includeSetting());
        assertEquals(2, with.methodCount());
    }
}
