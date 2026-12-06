package com.proofix.agent.setup;

import com.proofix.runner.facts.model.Endpoint;
import com.proofix.runner.facts.model.FactStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** GET-only by default; write pages only when allow-listed (with a warning); samples fill path variables. */
class PagePlanTest {

    @TempDir
    Path tmp;

    static Endpoint ep(String method, String path) {
        return new Endpoint(method, path, List.of(), "com.acme.C.m", ".", FactStatus.KNOWN, null, null, List.of());
    }

    static final List<Endpoint> SCAN = List.of(ep("GET", "/accounts"), ep("GET", "/accounts/{accountId}"),
            ep("POST", "/accounts"), ep("DELETE", "/accounts/{accountId}"), ep("ANY", "/status"), ep("GET", "/files/**"),
            new Endpoint("GET", null, List.of(), "com.acme.C.dyn", ".", FactStatus.UNRESOLVED, "computed", "base + x", List.of()));

    static DevBuddyConfig.Pages pages(String yml) throws Exception {
        return DevBuddyConfig.parse("target: {mode: attach}\nready: {healthUrl: /h}\npages: " + yml + "\n").pages();
    }

    static List<String> names(PagePlan.Plan p) {
        return p.pages().stream().map(PagePlan.Planned::page).toList();
    }

    static String reason(PagePlan.Plan p, String page) {
        return p.skipped().stream().filter(s -> s.page().equals(page)).findFirst().orElseThrow().reason();
    }

    @Test
    void getOnlyByDefaultAndVariablesNeedSamples() throws Exception {
        PagePlan.Plan p = PagePlan.plan(SCAN, pages("{}"), tmp);
        assertEquals(List.of("GET /accounts", "GET /status"), names(p));
        assertTrue(reason(p, "GET /accounts/{accountId}").contains("pages.samples.accountId"));
        assertTrue(reason(p, "POST /accounts").contains("allowWrite"));
        assertTrue(reason(p, "DELETE /accounts/{accountId}").contains("allowWrite"));
        assertTrue(reason(p, "GET /files/**").contains("wildcard"));
        assertTrue(p.skipped().stream().anyMatch(s -> s.reason().contains("could not be read")));
        assertTrue(p.warnings().isEmpty());
    }

    @Test
    void samplesByNameOrByPage() throws Exception {
        PagePlan.Plan p = PagePlan.plan(SCAN, pages("{samples: {accountId: 7}}"), tmp);
        assertTrue(p.pages().stream().anyMatch(x -> x.path().equals("/accounts/7")));
        p = PagePlan.plan(SCAN, pages("{samples: {accountId: 7, 'GET /accounts/{accountId} accountId': 'a b'}}"), tmp);
        assertTrue(p.pages().stream().anyMatch(x -> x.path().equals("/accounts/a%20b")));
    }

    @Test
    void writePagesOnlyWhenAllowListedWithAWarning() throws Exception {
        Files.writeString(tmp.resolve("new.json"), "{\"name\":\"x\"}");
        PagePlan.Plan p = PagePlan.plan(SCAN, pages("{allowWrite: ['POST /accounts'], bodies: {'POST /accounts': new.json}}"), tmp);
        PagePlan.Planned post = p.pages().stream().filter(x -> x.page().equals("POST /accounts")).findFirst().orElseThrow();
        assertTrue(post.writes());
        assertEquals("{\"name\":\"x\"}", new String(post.body()));
        assertTrue(p.warnings().get(0).contains("test database"));
        assertTrue(reason(p, "DELETE /accounts/{accountId}").contains("allowWrite"));
    }

    @Test
    void includeAndExcludeNarrowTheList() throws Exception {
        PagePlan.Plan p = PagePlan.plan(SCAN, pages("{include: ['GET /accounts', 'GET /status'], exclude: ['GET /status']}"), tmp);
        assertEquals(List.of("GET /accounts"), names(p));
        assertEquals("excluded in pages.exclude", reason(p, "GET /status"));
    }
}
