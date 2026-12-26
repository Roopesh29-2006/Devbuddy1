package com.proofix.agent.ui;

import com.proofix.agent.polyglot.LoginGate;
import com.proofix.agent.polyglot.PolyglotRepoService;
import com.proofix.agent.polyglot.RealAddresses;
import com.proofix.agent.polyglot.TestLogin;
import com.proofix.runner.angio.AngioException;
import com.proofix.runner.polyglot.PolyglotEndpoint;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

/** The pages of the last check that asked for a login, and a second look at them with a test account: one GET each, no load. */
record LoginCheck(String baseUrl, List<PolyglotEndpoint> endpoints, List<Map<String, Object>> rows, int targetMs,
                  List<String> loginPages, List<String> asked, int needLogin) {

    static final String NOT_ALLOWED = "This test account may not open this page.";

    static final String WORKS = "Work with this account";
    static final String OTHERS = "Only for staff or other users";
    static final String ADDRESS = "Need a real address";
    static final String REDIRECTS = "Only redirect";
    static final String FAILED = "Answered with an error or need more input";
    static final String SAFETY = "Skipped for safety, opening it may change something";
    private static final String WRITES = "Would change data, not opened";
    private static final String ALLOWED = "Change data, tested because you allowed it";
    /** The order on the page: the working pages first. */
    static final List<String> GROUPS = List.of(WORKS, OTHERS, ADDRESS, REDIRECTS, FAILED, SAFETY, WRITES, ALLOWED);

    /** {@code rows}: null after a login that was lost, for then nothing is known; else each has its {@code group}. */
    record Result(String text, int opened, int of, int more, List<Map<String, Object>> rows) {}

    /** {@code loginAt}: where each page (by the address that was opened) sent its visitor. */
    static LoginCheck of(String baseUrl, List<PolyglotEndpoint> endpoints, List<Map<String, Object>> rows, Map<String, String> loginAt, int targetMs) {
        Map<String, List<String>> by = new LinkedHashMap<>();
        Map<String, String> whole = new LinkedHashMap<>();
        Set<String> asked = new LinkedHashSet<>();
        int need = 0;
        for (Map<String, Object> r : rows) {
            if (!r.containsKey("login")) continue;
            need++;
            if (!"GET".equals(r.get("method"))) continue;
            String page = (String) r.get("path");
            asked.add(page);
            String to = loginAt.get(page);
            if (to == null) continue;
            String plain = to.split("[?#]", 2)[0];
            by.computeIfAbsent(plain, k -> new ArrayList<>()).add(page);
            whole.putIfAbsent(plain, to);
        }
        List<String> pages = by.keySet().stream().sorted(Comparator.comparing((String p) -> !TestLogin.own(baseUrl, p)).thenComparing(p -> -by.get(p).size())).toList();
        Set<String> order = new LinkedHashSet<>();
        for (String p : pages) order.addAll(by.get(p));
        order.addAll(asked);
        return new LoginCheck(baseUrl, endpoints, rows, targetMs, pages.stream().map(whole::get).toList(), List.copyOf(order), need);
    }

    /** Whether the person is asked for a test account. */
    boolean canLogIn() {
        return !loginPages.isEmpty() && !asked.isEmpty() && TestLogin.own(baseUrl, loginPages.get(0));
    }

    /** One line about these pages, or null when none needs a login. */
    String note() {
        if (needLogin == 0) return null;
        String n = LoginGate.need(needLogin);
        if (canLogIn()) return n + " Use a test account?";
        return n + " " + (!loginPages.isEmpty() ? TestLogin.OTHER_SITE : "The app doesn't say where its login page is, so DevBuddy can't log in.");
    }

    private static boolean open(Map<String, Object> row) {
        int code = ((Number) row.get("httpCode")).intValue();
        return code >= 200 && code < 300 && !row.containsKey("login") && !row.containsKey("sentOn");
    }

    private static boolean sendsOn(Map<String, Object> row) {
        return row.containsKey("sentOn") || ((Number) row.get("httpCode")).intValue() / 100 == 3 && !row.containsKey("login");
    }

    private static boolean counts(Map<String, Object> row) {
        return "GET".equals(row.get("method")) && !"SKIPPED".equals(row.get("status"));
    }

    private static String group(Map<String, Object> row) {
        Object status = row.get("status");
        if (row.containsKey("mayChange")) return SAFETY;
        if (!"GET".equals(row.get("method"))) return "SKIPPED".equals(status) ? WRITES : ALLOWED;
        if (row.containsKey("login")) return OTHERS;
        if (UiWorkbench.NO_ADDRESS.equals(status)) return ADDRESS;
        return open(row) ? WORKS : sendsOn(row) ? REDIRECTS : FAILED;
    }

    /** "3 pages need a real address." on a line of its own; "" for none. */
    private static String line(Map<String, Integer> n, String group, String one, String more) {
        int k = n.getOrDefault(group, 0);
        return k == 0 ? "" : "\n" + (k == 1 ? "1 page " + one : k + " pages " + more) + ".";
    }

    /** Null when the login was ended meanwhile (the app was stopped). */
    Result look(TestLogin login, BiConsumer<Integer, Integer> progress) throws InterruptedException {
        RealAddresses real;
        try {
            real = RealAddresses.find(baseUrl, endpoints, login);
        } catch (AngioException | RuntimeException e) {
            real = RealAddresses.NONE;
        }
        long before = rows.stream().filter(LoginCheck::counts).filter(LoginCheck::open).count();
        List<Map<String, Object>> out = new ArrayList<>();
        int all = (int) rows.stream().filter(LoginCheck::again).count();
        int done = 0;
        boolean lost = false;
        try (HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER).proxy(HttpClient.Builder.NO_PROXY).build()) {
            for (Map<String, Object> old : rows) {
                if (login.ended()) return null;
                Map<String, Object> row = new LinkedHashMap<>(old);
                out.add(row);
                if (!again(old)) continue;
                one(http, login, row, real);
                if ("AUTH".equals(row.get("status")) && !login.works(http)) {
                    lost = true;
                    break;
                }
                progress.accept(++done, all);
            }
            lost |= !login.works(http);
        }
        if (login.ended()) return null;
        if (lost) return new Result(TestLogin.LOST + ". The app asked for it again, so there is no result with the test account.", 0, 0, 0, null);
        long opened = out.stream().filter(LoginCheck::counts).filter(LoginCheck::open).count();
        long of = out.stream().filter(LoginCheck::counts).count();
        Map<String, Integer> n = new HashMap<>();
        for (Map<String, Object> r : out) {
            r.put("group", group(r));
            if ("GET".equals(r.get("method"))) n.merge(group(r), 1, Integer::sum);
        }
        String text = "Logged in with the test account.\n" + (opened == 1 ? "1 page works" : opened + " pages work") + " with this account, " + (opened - before) + " more than before."
                + line(n, OTHERS, "is only for staff or other users", "are only for staff or other users")
                + line(n, ADDRESS, "needs a real address", "need a real address")
                + line(n, REDIRECTS, "only redirects", "only redirect")
                + line(n, FAILED, "answered with an error or needs more input", "answered with an error or need more input")
                + line(n, SAFETY, "was skipped for safety: opening it may change something", "were skipped for safety: opening them may change something");
        return new Result(text, (int) opened, (int) of, (int) (opened - before), out);
    }

    private static boolean again(Map<String, Object> row) {
        return "GET".equals(row.get("method")) && (row.containsKey("login") || UiWorkbench.NO_ADDRESS.equals(row.get("status")));
    }

    private void one(HttpClient http, TestLogin login, Map<String, Object> row, RealAddresses real) throws InterruptedException {
        String page = (String) row.get("page");
        String known = real.of(page);
        boolean madeUp = known == null && RealAddresses.needsOne(page);
        row.remove("login");
        row.remove("note");
        row.put("probeMs", 0.0);
        row.put("p95Ms", 0.0);
        row.put("errorRatePct", 0.0);
        if (known != null) {
            row.put("path", known);
            row.put("endpoint", "GET " + known);
        }
        if (RealAddresses.acts((String) row.get("path"))) {
            row.put("status", "SKIPPED");
            row.put("httpCode", 0);
            row.put("mayChange", true);
            row.put("note", RealAddresses.MAY_CHANGE);
            return;
        }
        TestLogin.Look look = login.look(http, (String) row.get("path"));
        int code = look.status();
        row.put("httpCode", code);
        if (look.asks()) {
            row.put("status", "AUTH");
            row.put("login", true);
            row.put("note", NOT_ALLOWED);
        } else if (code == 404 && madeUp) {
            row.put("status", UiWorkbench.NO_ADDRESS);
            row.put("note", "not tested: DevBuddy found no real address for " + page);
        } else if (code >= 200 && code < 400) {
            row.put("status", look.ms() > targetMs ? "DEGRADED" : "PASS");
            row.put("probeMs", look.ms());
            row.put("p95Ms", look.ms());
        } else if (code == 400 || code == 422) {
            row.put("status", "SCHEMA");
        } else {
            row.put("status", code == 404 || code == 405 ? "NOT_FOUND" : "ERROR");
            row.put("errorRatePct", 100.0);
        }
    }
}
