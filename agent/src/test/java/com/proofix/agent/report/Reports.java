package com.proofix.agent.report;

import com.proofix.agent.TestMap;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Report arguments as the model would send them, against {@link TestMap}'s map and run. */
final class Reports {
    private Reports() {}

    static Map<String, Object> runRef(String metric, Object value) {
        Map<String, Object> m = new HashMap<>();
        m.put("runId", TestMap.RUN);
        m.put("metric", metric);
        if (value != null) m.put("value", value);
        return m;
    }

    static Map<String, Object> nodeRef(String node, String metric, Object value) {
        Map<String, Object> m = runRef(metric, value);
        m.put("node", node);
        return m;
    }

    static Map<String, Object> mapRef(String node) {
        return Map.of("node", node);
    }

    static Map<String, Object> claim(String text, Object... refs) {
        return Map.of("text", text, "evidence", List.of(refs));
    }

    static Map<String, Object> problem() {
        Map<String, Object> a = new HashMap<>();
        a.put("shape", "problem");
        a.put("page", "POST /checkout");
        a.put("problem", claim("At 50 users checkout averages 420 ms and the slowest 5% take 499 ms.",
                runRef("avgMs", 420), runRef("p95Ms", 499)));
        Map<String, Object> rc = new HashMap<>(claim("Checkouts wait for a free database connection: 80% of the time.",
                nodeRef(TestMap.POOL, "selfShare", 0.8)));
        rc.put("status", "measured");
        a.put("rootCause", rc);
        a.put("evidence", List.of(
                claim("CartItemRepository.findById runs 50 times per checkout.", nodeRef(TestMap.REPO, "callsPerRequest", 50)),
                claim("Postgres takes 18% of the time over 53 calls.", nodeRef(TestMap.POSTGRES, "selfShare", 0.18))));
        a.put("proposedFix", claim("Load the cart items in one query in CheckoutService.checkout instead of one per item.",
                mapRef(TestMap.SERVICE)));
        a.put("proof", List.of(claim("The pool wait is 333 ms per checkout.", nodeRef(TestMap.POOL, "selfMsPerRequest", 333))));
        a.put("limits", List.of("one page only", "loopback network"));
        a.put("stillUnknown", List.of("whether a bigger pool alone helps"));
        return a;
    }

    static Map<String, Object> healthy() {
        Map<String, Object> a = new HashMap<>();
        a.put("shape", "healthy");
        a.put("page", "POST /checkout");
        a.put("verdict", claim("No problem found up to 50 users.", runRef("users", 50)));
        a.put("whyItHoldsUp", List.of(claim("0 errors at 50 users.", runRef("errors", 0)),
                claim("The page's own time is under 1%.", nodeRef(TestMap.CHECKOUT, "selfShare", 0.007))));
        a.put("evidence", List.of(claim("Average 420 ms at 50 users.", runRef("avgMs", 420))));
        a.put("limits", List.of("not tested above 50 users", "other pages not tested"));
        a.put("watchOuts", List.of(claim("The connection pool is the part closest to its limit.",
                nodeRef(TestMap.POOL, "selfShare", 0.8), mapRef(TestMap.POOL))));
        return a;
    }
}
