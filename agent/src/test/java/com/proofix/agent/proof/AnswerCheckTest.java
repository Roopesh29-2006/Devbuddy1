package com.proofix.agent.proof;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The answer check: same fields with other values is the same; a missing field or another status class is a change. */
class AnswerCheckTest {

    HttpServer server;
    final List<String> bodies = new ArrayList<>();
    final AtomicInteger calls = new AtomicInteger();
    volatile int status = 200;
    volatile String reply = "{}";

    String start() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", x -> {
            calls.incrementAndGet();
            bodies.add(new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8) + " " + x.getRequestMethod());
            byte[] b = reply.replace("N", Integer.toString(calls.get())).getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(status, b.length);
            x.getResponseBody().write(b);
            x.close();
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    @Test
    void sameFieldsWithOtherValuesAreTheSame() throws Exception {
        String url = start();
        reply = "{\"orderId\":N,\"total\":12N,\"lines\":[{\"sku\":\"aN\",\"price\":N}],\"meta\":{\"at\":\"tN\"}}";
        AnswerCheck.Answers before = AnswerCheck.check(url, "POST", "/orders", "{\"id\":1}".getBytes());
        assertEquals(3, calls.get());
        assertEquals(List.of("{\"id\":1} POST", "{\"id\":1} POST", "{\"id\":1} POST"), bodies);
        assertEquals(new TreeSet<>(List.of("lines", "lines[].price", "lines[].sku", "meta", "meta.at", "orderId", "total")), before.fields());
        assertEquals(new TreeSet<>(List.of("2xx")), before.statuses());
        AnswerCheck.Answers after = AnswerCheck.check(url, "POST", "/orders", "{\"id\":1}".getBytes());
        AnswerCheck.Diff d = AnswerCheck.compare(before, after);
        assertTrue(d.same());
        assertEquals("same status, fields and values", d.line(), "every value differs between calls, so all are volatile");
        assertFalse(before.toJson().toString().contains("12"), "values are never kept");
    }

    /** An app that opens its port before its data is loaded: 404, then an empty list, then the real answer. */
    @Test
    void aJustStartedAppIsAskedAgainUntilItsAnswersSettle() throws Exception {
        String url = start();
        status = 404;
        Thread loading = new Thread(() -> {
            try {
                while (calls.get() < 3) Thread.sleep(20);
                reply = "[]";
                status = 200;
                while (calls.get() < 6) Thread.sleep(20);
                reply = "[{\"total\":5}]";
            } catch (InterruptedException ignored) {
            }
        });
        loading.start();
        AnswerCheck.Answers a = AnswerCheck.settled(url, "GET", "/orders", null, java.util.Set.of(), java.time.Duration.ofSeconds(20));
        loading.join();
        assertTrue(a.working());
        assertTrue(a.fields().contains("[].total"), a.fields().toString());

        status = 401;
        AnswerCheck.Answers no = AnswerCheck.settled(url, "GET", "/orders", null, java.util.Set.of(), java.time.Duration.ofMillis(10));
        assertTrue(no.rejected());
        assertFalse(no.working());
    }

    @Test
    void aMissingFieldIsAChange() throws Exception {
        String url = start();
        reply = "{\"orderId\":1,\"total\":5,\"count\":2}";
        AnswerCheck.Answers before = AnswerCheck.check(url, "POST", "/orders", null);
        reply = "{\"orderId\":1,\"count\":2,\"totalCents\":5}";
        AnswerCheck.Diff d = AnswerCheck.compare(before, AnswerCheck.check(url, "POST", "/orders", null));
        assertFalse(d.same());
        assertEquals(List.of("total"), d.missing());
        assertEquals("changed: missing fields: total; new fields: totalCents", d.line());
    }

    @Test
    void anotherStatusClassIsAChange() throws Exception {
        String url = start();
        reply = "{\"orderId\":1}";
        AnswerCheck.Answers before = AnswerCheck.check(url, "GET", "/orders/1", null);
        status = 201;
        assertTrue(AnswerCheck.compare(before, AnswerCheck.check(url, "GET", "/orders/1", null)).same(), "201 is still 2xx");
        status = 500;
        AnswerCheck.Diff d = AnswerCheck.compare(before, AnswerCheck.check(url, "GET", "/orders/1", null));
        assertEquals("changed: status 2xx -> 5xx", d.line());
    }

    @Test
    void noAnswerIsAChange() throws Exception {
        String url = start();
        AnswerCheck.Answers before = AnswerCheck.check(url, "GET", "/", null);
        server.stop(0);
        server = null;
        AnswerCheck.Answers after = AnswerCheck.check(url, "GET", "/", null);
        assertEquals(3, after.failed());
        assertEquals("changed: status 2xx -> no answer", AnswerCheck.compare(before, after).line());
    }
}
