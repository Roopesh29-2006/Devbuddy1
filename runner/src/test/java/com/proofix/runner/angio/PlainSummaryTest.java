package com.proofix.runner.angio;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PlainSummaryTest {

    private static LoadGenerator.Result load(long requests, long errors, Map<String, Long> kinds, long avgMs, long p95Ms,
                                             boolean capped) {
        return new LoadGenerator.Result(0, 60_000_000_000L, requests, requests - errors, errors, kinds,
                new LatencyStats(requests, avgMs * 1_000_000, avgMs * 1_000_000, p95Ms * 1_000_000, p95Ms * 1_000_000, p95Ms * 1_000_000),
                requests / 60.0, capped);
    }

    private static TraceFile.Measure trace(long traced, double avg, long min, long max) {
        return new TraceFile.Measure(traced, avg, min, max, LatencyStats.of(new long[0]), 0, 0);
    }

    @Test
    void theHappyPath() {
        String s = PlainSummary.of("/checkout", 50, Duration.ofSeconds(60), load(6000, 0, Map.of(), 4100, 6300, false),
                trace(6000, 53, 53, 53), 1.0);
        assertEquals("Sent 50 virtual users to checkout for 60 seconds. Average checkout time: 4.1 s (slowest 5%: 6.3 s). "
                + "Requests: 6000, about 100 per second. Errors: 0. Each checkout made 53 database calls.", s);
    }

    @Test
    void errorsAndPartialTracing() {
        String s = PlainSummary.of("/api/orders/{id}", 10, Duration.ofMinutes(2),
                load(1000, 25, Map.of("500", 20L, "timeout", 5L), 38, 91, false), trace(500, 11.4, 11, 12), 1.0);
        assertEquals("Sent 10 virtual users to orders for 2 minutes. Average orders time: 38 ms (slowest 5%: 91 ms). "
                + "Requests: 1000, about 17 per second. Errors: 25 (2.5%, mostly HTTP 500). "
                + "Each orders made about 11 database calls (from 500 of 1000 requests traced).", s);
    }

    @Test
    void nothingTracedIsSaidPlainly() {
        String s = PlainSummary.of("/", 1, Duration.ofSeconds(1), load(10, 0, Map.of(), 2, 3, true), trace(0, 0, 0, 0), 1.0);
        assertEquals("Sent 1 virtual user to the endpoint for 1 second. Average response time: 2.0 ms (slowest 5%: 3.0 ms). "
                + "Requests: 10, about 0 per second. Errors: 0. No traces were recorded for this endpoint, so database "
                + "calls could not be counted. The run stopped early at the 1000000-request limit.", s);
    }

    @Test
    void noRequestsAtAll() {
        assertEquals("Sent 5 virtual users to checkout for 1 second. No request finished, so there is nothing to measure.",
                PlainSummary.of("/checkout", 5, Duration.ofSeconds(1), load(0, 0, Map.of(), 0, 0, false), null, 1.0));
    }

    @Test
    void sampledRunsSayHowManyRequestsTheCountIsBasedOn() {
        String s = PlainSummary.of("/checkout", 10, Duration.ofSeconds(60), load(240000, 0, Map.of(), 2, 5, false),
                trace(23950, 53, 53, 53), 0.1);
        assertEquals("Sent 10 virtual users to checkout for 60 seconds. Average checkout time: 2.0 ms (slowest 5%: 5.0 ms). "
                + "Requests: 240000, about 4000 per second. Errors: 0. "
                + "Each checkout made 53 database calls (counted on 23950 sampled requests, 10% of requests traced).", s);
    }

    @Test
    void tooFewSampledTracesAreFlagged() {
        String s = PlainSummary.of("/checkout", 10, Duration.ofSeconds(60), load(240000, 0, Map.of(), 2, 5, false),
                trace(9000, 47.6, 20, 53), 0.1);
        assertEquals("Sent 10 virtual users to checkout for 60 seconds. Average checkout time: 2.0 ms (slowest 5%: 5.0 ms). "
                + "Requests: 240000, about 4000 per second. Errors: 0. "
                + "Each checkout made about 48 database calls (counted on 9000 sampled requests, 10% of requests traced). "
                + "Fewer traces arrived than expected (9000 of about 24000): the measuring agent may have dropped some, "
                + "so the database count may be low.", s);
        // a short run with few expected traces is not flagged
        String small = PlainSummary.of("/checkout", 1, Duration.ofSeconds(1), load(200, 0, Map.of(), 2, 5, false),
                trace(10, 53, 53, 53), 0.1);
        assertEquals(false, small.contains("Fewer traces"));
    }

    @Test
    void rateLimitedAnswersAreSaidSeparately() {
        LoadGenerator.Result r = new LoadGenerator.Result(0, 60_000_000_000L, 9_000, 5_950, 50, Map.of("500", 50L),
                new LatencyStats(6_000, 40_000_000, 40_000_000, 90_000_000, 90_000_000, 90_000_000), 150, false, 3_000, Map.of("429", 3_000L));
        String s = PlainSummary.of("/checkout", 50, Duration.ofSeconds(60), r, trace(6000, 53, 53, 53), 1.0);
        assertEquals("Sent 50 virtual users to checkout for 60 seconds. Average checkout time: 40 ms (slowest 5%: 90 ms). "
                + "Requests: 9000, about 150 per second. Errors: 50 (0.8%, mostly HTTP 500). Rate-limited: 3000 (the app's"
                + " limiter answered; not counted as errors or in the times). Each checkout made 53 database calls.", s);
    }

    @Test
    void everyRequestRateLimitedHasNothingToTime() {
        LoadGenerator.Result r = new LoadGenerator.Result(0, 60_000_000_000L, 800, 0, 0, Map.of(),
                LatencyStats.of(new long[0]), 13, false, 800, Map.of("429", 800L));
        assertEquals("Sent 50 virtual users to checkout for 60 seconds. The app's rate limiter answered every request (800),"
                + " so there is nothing to time: its protection working, not the app breaking.",
                PlainSummary.of("/checkout", 50, Duration.ofSeconds(60), r, trace(0, 0, 0, 0), 1.0));
    }

    @Test
    void formatting() {
        assertEquals("0.4 ms", PlainSummary.time(400_000));
        assertEquals("38 ms", PlainSummary.time(38_000_000));
        assertEquals("1.0 s", PlainSummary.time(999_999_999));
        assertEquals("90 seconds", PlainSummary.duration(Duration.ofSeconds(90)));
        assertEquals("5 minutes", PlainSummary.duration(Duration.ofMinutes(5)));
        assertEquals("500 ms", PlainSummary.duration(Duration.ofMillis(500)));
        assertEquals("cart items", PlainSummary.noun("/cart-items"));
        assertEquals("people", PlainSummary.noun("/people/7"));
        assertEquals("topic", PlainSummary.noun("/topic/7/hello-all"));
        assertEquals("owners", PlainSummary.noun("/owners?lastName="));
        assertEquals("the endpoint", PlainSummary.noun("/{id}"));
    }
}
