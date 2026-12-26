package com.proofix.runner.angio;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BoundedCloseTest {

    @Test
    void aRequestThatNeverEndsDoesNotHoldTheCloseUp() throws Exception {
        try (ServerSocket silent = new ServerSocket(0, 10, InetAddress.getLoopbackAddress())) { // accepts, never answers
            ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
            HttpClient client = HttpClient.newBuilder().executor(pool).build();
            CompletableFuture<?> never = client.sendAsync(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + silent.getLocalPort() + "/")).build(), HttpResponse.BodyHandlers.discarding());
            silent.accept();
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> new BoundedClose(client, pool, Duration.ofMillis(300)).close());
            assertTrue(never.handle((answer, error) -> error != null).get(5, TimeUnit.SECONDS), "ended by the close; another thread says so a moment later");
            assertTrue(client.isTerminated() && pool.isShutdown());
        }
    }

    /** The app sends its headers and then stalls in the middle of the answer: the request's own time limit has ended by then. */
    @Test
    void anAnswerThatStallsHalfwayIsATimeoutNotAnEndlessTest() throws Exception {
        try (ServerSocket app = new ServerSocket(0, 10, InetAddress.getLoopbackAddress())) {
            Thread.ofVirtual().start(() -> {
                try {
                    while (true) {
                        var s = app.accept();
                        s.getInputStream().read();
                        s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\nx".getBytes(StandardCharsets.US_ASCII));
                        s.getOutputStream().flush();
                    }
                } catch (java.io.IOException e) {
                    // the test is over
                }
            });
            LoadGenerator gen = new LoadGenerator(LoadGenerator.MAX_REQUESTS, Duration.ofMillis(500), Duration.ofMillis(500));
            LoadGenerator.Result r = assertTimeoutPreemptively(Duration.ofSeconds(15), () -> gen.run(new LoadGenerator.Spec(
                    "http://127.0.0.1:" + app.getLocalPort(), "GET", "/", null, 2, Duration.ofSeconds(1), Duration.ZERO)));
            assertEquals(2, r.requests());
            assertEquals(2, r.errorsByKind().get("timeout"));
        }
    }
}
