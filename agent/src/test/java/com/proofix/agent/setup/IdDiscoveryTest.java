package com.proofix.agent.setup;

import com.proofix.agent.rate.RateTest;
import com.proofix.runner.angio.RateLoadGenerator;
import com.proofix.runner.angio.RequestAuth;
import com.proofix.runner.angio.VerifiedTarget;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Real ids read from the app's own links: nested ids stay together, page names are never ids, and ids are never printed. */
class IdDiscoveryTest {

    static final Map<String, String> SITE = Map.of(
            "/orders", "<a href=\"/orders/new\">New</a><a href=\"/orders/find\">Find</a>"
                    + "<a href=\"/orders/3\">A</a><a href='/orders/7?tab=1'>B</a><a href=\"https://elsewhere.example/x\">x</a>",
            // relative links, as server-rendered pages often write them
            "/orders/3", "<a href=\"3/edit\">Edit</a><a href=\"3/items/11/edit\">Item</a>",
            "/orders/7", "<a href=\"7/items/12/edit\">Item</a><a href=\"7/items/new\">Add</a>");

    final List<String> read = new ArrayList<>();

    IdDiscovery.Fetch site() {
        return path -> {
            read.add(path);
            String body = SITE.get(path);
            return body == null ? new IdDiscovery.Got(404, "text/html", null, null) : new IdDiscovery.Got(200, "text/html", body, null);
        };
    }

    static PagePlan.Plan plan() {
        return new PagePlan.Plan(List.of(
                new PagePlan.Planned("GET /orders", "GET", "/orders", null, false),
                new PagePlan.Planned("GET /orders/new", "GET", "/orders/new", null, false),
                new PagePlan.Planned("GET /orders/{orderId}", "GET", "/orders/1", null, false, List.of("/orders/1"), PagePlan.FROM_SAMPLES)),
                List.of(new PagePlan.Skipped("GET /orders/{orderId}/items/{itemId}/edit", "no id", true),
                        new PagePlan.Skipped("GET /oops", "excluded in pages.exclude")),
                List.of());
    }

    static PagePlan.Planned page(PagePlan.Plan p, String name) {
        return p.pages().stream().filter(x -> x.page().equals(name)).findFirst().orElse(null);
    }

    @Test
    void idsComeFromTheAppsLinksAndNestedIdsStayTogether() {
        IdDiscovery.Result r = IdDiscovery.discover(plan(), site());
        PagePlan.Planned one = page(r.plan(), "GET /orders/{orderId}");
        assertEquals(List.of("/orders/3", "/orders/7"), one.paths(), "\"new\" and \"find\" are pages, not ids; other hosts are ignored");
        assertEquals(PagePlan.FROM_APP, one.ids());
        PagePlan.Planned item = page(r.plan(), "GET /orders/{orderId}/items/{itemId}/edit");
        assertEquals(List.of("/orders/3/items/11/edit", "/orders/7/items/12/edit"), item.paths(), "pairs seen together in one link");
        assertEquals(2, r.found());
        assertEquals(1, r.revived());
        assertEquals(1, r.plan().skipped().size(), "the excluded page stays skipped");
        assertTrue(read.size() <= IdDiscovery.MAX_FETCHES);
        assertEquals(List.of("/orders", "/orders/new", "/orders/3", "/orders/7"), read, "the plan's own GET pages, then a few detail pages");
    }

    @Test
    void jsonListsGiveTheirIdFields() {
        PagePlan.Plan p = new PagePlan.Plan(List.of(new PagePlan.Planned("GET /api/things", "GET", "/api/things", null, false)),
                List.of(new PagePlan.Skipped("GET /api/things/{id}", "no id", true)), List.of());
        IdDiscovery.Result r = IdDiscovery.discover(p, path -> new IdDiscovery.Got(200, "application/json",
                "{\"content\":[{\"id\":5,\"name\":\"a\"},{\"id\":\"a9\"},{\"name\":\"no id\"}]}", null));
        assertEquals(List.of("/api/things/5", "/api/things/a9"), page(r.plan(), "GET /api/things/{id}").paths());
    }

    @Test
    void aRedirectsTargetCountsAsALink() {
        PagePlan.Plan p = new PagePlan.Plan(List.of(new PagePlan.Planned("GET /latest", "GET", "/latest", null, false)),
                List.of(new PagePlan.Skipped("GET /posts/{postId}", "no id", true)), List.of());
        IdDiscovery.Result r = IdDiscovery.discover(p, path -> new IdDiscovery.Got(302, null, null, "/posts/42"));
        assertEquals(List.of("/posts/42"), page(r.plan(), "GET /posts/{postId}").paths());
    }

    @Test
    void nothingFoundKeepsTheSamplesAndOffReadsNothing() throws Exception {
        IdDiscovery.Result r = IdDiscovery.discover(plan(), path -> null);
        assertEquals(List.of("/orders/1"), page(r.plan(), "GET /orders/{orderId}").paths());
        assertEquals(PagePlan.FROM_SAMPLES, page(r.plan(), "GET /orders/{orderId}").ids());
        assertNull(page(r.plan(), "GET /orders/{orderId}/items/{itemId}/edit"));

        DevBuddyConfig off = DevBuddyConfig.parse("target: {mode: attach, port: 8080}\nready: {healthUrl: /health}\npages: {discoverIds: false}\n");
        RateTest.Inputs in = new RateTest.Inputs(off, VerifiedTarget.loopback("http://127.0.0.1:8080"), RequestAuth.none(), plan(), Duration.ZERO);
        assertSame(in, RateTest.withIds(in, site(), new PrintStream(new ByteArrayOutputStream())));
        assertTrue(read.isEmpty());
    }

    @Test
    void idsAreNeverPrintedAndRequestsGoToEachInTurn() throws Exception {
        DevBuddyConfig on = DevBuddyConfig.parse("target: {mode: attach, port: 8080}\nready: {healthUrl: /health}\n");
        VerifiedTarget t = VerifiedTarget.loopback("http://127.0.0.1:8080");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        RateTest.Inputs in = RateTest.withIds(new RateTest.Inputs(on, t, RequestAuth.none(), plan(), Duration.ZERO), site(), new PrintStream(out));
        assertTrue(out.toString().startsWith("Real ids: read 4 pages of your app (GET only); ids found for 2 pages (1 of them skipped before)."), out.toString());
        assertFalse(out.toString().contains("/orders/3") || out.toString().contains("11"), out.toString());
        RateLoadGenerator.Page page = RateTest.pages(in).stream().filter(p -> p.name().equals("GET /orders/{orderId}")).findFirst().orElseThrow();
        assertEquals(2, page.addresses());
        assertEquals("/orders/3", page.uri(0).getPath());
        assertEquals("/orders/7", page.uri(1).getPath());
        assertEquals("/orders/3", page.uri(2).getPath());
    }
}
