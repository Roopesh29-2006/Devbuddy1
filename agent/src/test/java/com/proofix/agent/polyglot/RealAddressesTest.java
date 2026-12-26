package com.proofix.agent.polyglot;

import com.proofix.runner.polyglot.PolyglotEndpoint;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Real addresses come from the app's own links; a link that may change something is never opened. */
class RealAddressesTest {

    HttpServer app;
    String base;
    final Set<String> opened = ConcurrentHashMap.newKeySet();
    final Map<String, String> site = new ConcurrentHashMap<>();

    @BeforeEach
    void start() throws Exception {
        app = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 16);
        app.createContext("/", x -> {
            String path = x.getRequestURI().getPath();
            opened.add(x.getRequestMethod() + " " + path);
            String body = site.get(path);
            if (body == null) {
                x.sendResponseHeaders(404, -1);
            } else {
                byte[] b = body.getBytes(StandardCharsets.UTF_8);
                x.getResponseHeaders().add("Content-Type", body.startsWith("[") || body.startsWith("{") ? "application/json" : "text/html; charset=utf-8");
                x.sendResponseHeaders(200, b.length);
                x.getResponseBody().write(b);
            }
            x.close();
        });
        app.start();
        base = "http://127.0.0.1:" + app.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        app.stop(0);
    }

    private static List<PolyglotEndpoint> pages(String... paths) {
        return Stream.of(paths).map(p -> p.contains(" ") ? p : "GET " + p).map(p -> new PolyglotEndpoint(p.split(" ")[0], p.split(" ")[1], "", 0, "django", "")).toList();
    }

    @Test
    void linksGiveTheRealAddresses() throws Exception {
        site.put("/", "<a href='/democon/'>DemoCon</a> <a href=\"https://example.com/other/\">x</a>");
        site.put("/democon/", "<a href=\"schedule/?day=1#top\">Schedule</a>");
        site.put("/democon/schedule/", "<a href=" + base + "/democon/talk/A1B2/>Talk</a>");
        site.put("/democon/talk/A1B2/", "Hello");
        site.put("/democon/export/", "nobody links to this");
        RealAddresses r = RealAddresses.find(base, pages("/", "/<slug:event>/", "/<slug:event>/schedule/", "/<slug:event>/talk/<slug:slug>/",
                "/<slug:event>/export/", "/<slug:event>/talk/<slug:slug>/ical/", "/<slug:event>/room/<int:pk>/", "/api/events/<slug:event>/", "/other/<int:id>/"));
        assertEquals("/democon/", r.of("/<slug:event>/"));
        assertEquals("/democon/schedule/", r.of("/<slug:event>/schedule/"));
        assertEquals("/democon/talk/A1B2/", r.of("/<slug:event>/talk/<slug:slug>/"));
        assertEquals("/democon/export/", r.of("/<slug:event>/export/"), "from the beginning of the other pages");
        assertEquals("/democon/talk/A1B2/ical/", r.of("/<slug:event>/talk/<slug:slug>/ical/"));
        assertEquals("/api/events/democon/", r.of("/api/events/<slug:event>/"), "an event is the same thing everywhere");
        assertNull(r.of("/<slug:event>/room/<int:pk>/"), "no guess for a number nobody showed");
        assertNull(r.of("/other/<int:id>/"));
        assertEquals(8, r.needed());
        assertEquals(6, r.found());
    }

    @Test
    void linksThatMayChangeSomethingAreNeverOpened() throws Exception {
        site.put("/", "<a href='/item/5/delete/'>x</a><a href='/item/5/'>y</a><a href='/logout/7'>z</a><a href='/item/5/send-mail/'>m</a>");
        site.put("/item/5/", "<a href='/item/5/delete/'>x</a>");
        RealAddresses r = RealAddresses.find(base, pages("/", "/item/<int:id>/", "/item/<int:id>/delete/", "/item/<int:id>/send-mail/", "/logout/<int:id>", "/reset/", "POST /item/<int:id>/"));
        assertEquals("/item/5/", r.of("/item/<int:id>/"));
        assertNull(r.of("/item/<int:id>/delete/"));
        assertEquals(Set.of("GET /", "GET /item/5/"), opened);
        assertFalse(RealAddresses.acts("/items/latest/"));
        for (String out : List.of("/log-out", "/log_out/", "/users/sign-out", "/sign_out", "/log-off", "/sign.off", "/log/out")) assertTrue(RealAddresses.acts(out), out);
        for (String in : List.of("/log-in", "/blog/outdoor", "/catalog/output", "/logs", "/design/offers")) assertFalse(RealAddresses.acts(in), in);
    }

    @Test
    void listsOfAJsonAppGiveNamesToo() throws Exception {
        site.put("/api/articles", "{\"articles\":[{\"slug\":\"delete\",\"id\":1},{\"slug\":\"../admin\"},{\"slug\":\"first-post\",\"author\":{\"username\":\"ann\"}}]}");
        site.put("/api/articles/first-post", "{\"id\":1}");
        site.put("/api/articles/first-post/comments", "[]");
        site.put("/api/people/ann", "{}");
        site.put("/api/orders", "[{\"id\":7}]");
        site.put("/api/orders/7", "{}");
        RealAddresses r = RealAddresses.find(base, pages("/api/articles", "/api/articles/:slug", "/api/articles/:slug/comments", "/api/people/:username",
                "/api/orders", "/api/orders/{orderId}", "/api/tags/:slug", "DELETE /api/orders/{orderId}"));
        assertEquals("/api/articles/first-post", r.of("/api/articles/:slug"));
        assertEquals("/api/articles/first-post/comments", r.of("/api/articles/:slug/comments"));
        assertEquals("/api/people/ann", r.of("/api/people/:username"));
        assertEquals("/api/orders/7", r.of("/api/orders/{orderId}"));
        assertNull(r.of("/api/tags/:slug"), "an article's name is not a tag's");
        assertTrue(opened.stream().allMatch(o -> o.startsWith("GET ") && !o.contains("delete") && !o.contains("admin")), opened.toString());
    }

    @Test
    void optionalPartsMayBeMissing() throws Exception {
        site.put("/", "<a href='/topic/7'>t</a>");
        site.put("/topic/7", "ok");
        List<PolyglotEndpoint> all = pages("/", "/topic/:id/:slug?", "/topic/:id/posts/:post", "/tags/:tag?");
        RealAddresses r = RealAddresses.find(base, all);
        assertEquals("/topic/7", r.of("/topic/:id/:slug?"));
        assertEquals("/tags", r.of("/tags/:tag?"));
        assertNull(r.of("/topic/:id/posts/:post"));
        assertEquals("/topic/:id/:slug?", TracedCheck.page(all, "GET", "/topic/7").path());
        assertEquals("/topic/:id/:slug?", TracedCheck.page(all, "GET", "/topic/7/hello").path());
        assertNull(TracedCheck.page(all, "GET", "/topic"));
    }

    @Test
    void aBrokenLinkIsNotTheLastWordAndJsonHasLinksToo() throws Exception {
        site.put("/", "<a href='/p/1'>gone</a><a href='/p/2'>here</a><a href='mailto:a@example.com'>m</a><a href='javascript:x()'>j</a><a href='http://['>bad</a>");
        site.put("/p/2", "ok");
        site.put("/api/", "{\"next\":\"" + base + "/api/users/3\",\"n\":[{\"url\":\"/api/tags/4\"}]}");
        site.put("/api/users/3", "{}");
        site.put("/api/tags/4", "{}");
        RealAddresses r = RealAddresses.find(base, pages("/", "/p/<int:id>", "/api/", "/api/users/<int:id>", "/api/tags/{id}"));
        assertEquals("/p/2", r.of("/p/<int:id>"));
        assertEquals("/api/users/3", r.of("/api/users/<int:id>"));
        assertEquals("/api/tags/4", r.of("/api/tags/{id}"));
    }

    @Test
    void otherProgramsAndComputersAreNeverAsked() throws Exception {
        HttpServer other = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 4);
        Set<String> there = ConcurrentHashMap.newKeySet();
        other.createContext("/", x -> {
            there.add(x.getRequestURI().getPath());
            x.sendResponseHeaders(200, -1);
            x.close();
        });
        other.start();
        try {
            site.put("/", "<a href='http://127.0.0.1:" + other.getAddress().getPort() + "/p/9'>other</a>");
            assertNull(RealAddresses.find(base, pages("/", "/p/<int:id>")).of("/p/<int:id>"));
            assertTrue(there.isEmpty());
            assertTrue(opened.stream().noneMatch(o -> o.contains("/p/")));
        } finally {
            other.stop(0);
        }
    }

    @Test
    void anAppWithoutSuchPagesIsNotOpened() throws Exception {
        assertEquals(0, RealAddresses.find(base, pages("/", "/a")).needed());
        assertTrue(opened.isEmpty());
    }
}
