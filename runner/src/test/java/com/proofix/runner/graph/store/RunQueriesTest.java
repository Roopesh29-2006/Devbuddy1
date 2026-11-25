package com.proofix.runner.graph.store;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RunQueriesTest {

    @Test
    void numbersInTheSummary() {
        assertEquals("53 calls per checkout", RunQueries.calls(52.97, "checkout"));
        assertEquals("1 call per checkout", RunQueries.calls(1.0, "checkout"));
        assertEquals("2.5 calls per request", RunQueries.calls(2.5, "request"));
        assertEquals("60%", RunQueries.pct(0.6));
        assertEquals("<1%", RunQueries.pct(0.004));
        assertEquals("0%", RunQueries.pct(0.0));
        assertEquals("<0.1 ms", RunQueries.ms(0.02));
        assertEquals("7.5 ms", RunQueries.ms(7.5));
        assertEquals("647 ms", RunQueries.ms(647.2));
    }

    static Map<String, Object> pool(Object max, String source, String profiles) {
        Map<String, Object> p = new java.util.HashMap<>();
        p.put("maxSize", max);
        p.put("maxSizeSource", source);
        p.put("maxSizeByProfile", profiles);
        return p;
    }

    static Map<String, Object> run(Object size, String source) {
        Map<String, Object> r = new java.util.HashMap<>();
        r.put("poolSize", size);
        r.put("poolSizeSource", source);
        return r;
    }

    @Test
    void thePoolSizeWording() {
        assertEquals("pool of 10, default", RunQueries.poolSize(pool(10L, "default", null), run(null, "not overridden at start")));
        assertEquals("pool of 20, configured", RunQueries.poolSize(pool(20L, "configured", null), run(null, "not overridden at start")));
        assertEquals("pool of 50 in this run, set at start; the code's config: 10, default",
                RunQueries.poolSize(pool(10L, "default", null), run(50L, "start-script override")));
        assertEquals("pool of 10, default; size in this run not recorded", RunQueries.poolSize(pool(10L, "default", null), run(null, "unknown")));
        assertEquals("pool of 10, default; size in this run not recorded", RunQueries.poolSize(pool(10L, "default", null), run(null, null)),
                "a run from before 2B-1b-3");
        assertEquals("size not readable from the config; size in this run not recorded",
                RunQueries.poolSize(pool(null, "unresolved", null), run(null, "unknown")));
        assertEquals("pool of 10, default; other profiles: postgres 40, test not readable",
                RunQueries.poolSize(pool(10L, "default", "{\"postgres\":40,\"test\":null}"), run(null, "not overridden at start")));
    }
}
