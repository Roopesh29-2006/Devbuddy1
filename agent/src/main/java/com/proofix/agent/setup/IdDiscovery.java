package com.proofix.agent.setup;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.proofix.runner.angio.AngioException;
import com.proofix.runner.angio.RequestAuth;
import com.proofix.runner.angio.VerifiedTarget;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Real ids for pages with path variables: before the test, DevBuddy reads the app's own pages (GET only, a bounded
 * number of requests, to the verified address only) and takes ids from the links in their answers (and the "id"
 * fields of JSON lists). A page like {@code GET /a/{aId}/b/{bId}} gets every (aId, bId) pair
 * seen together in one link, so nested ids always belong together. Each request then goes to the next address in
 * turn. Ids are values from the person's data: they are never printed, logged or saved (the report gives counts
 * only). Sample values in devbuddy.yml are the fallback when no id is found. Nothing is written to the app.
 */
public final class IdDiscovery {
    private IdDiscovery() {}

    /** At most this many reads of the app's pages. */
    public static final int MAX_FETCHES = 40;
    /** At most this many addresses per page. */
    public static final int MAX_IDS = 20;
    /** Pages read per id found, to find the ids nested under it. */
    static final int FOLLOW_PER_PAGE = 3;
    static final int MAX_BODY = 1 << 20;

    /** One read of the app: the status, content type, body (null when unreadable) and redirect target. */
    public record Got(int status, String contentType, String body, String location) {}

    public interface Fetch {
        /** GET {@code path} on the app; null when it failed. */
        Got get(String path);
    }

    /** {@code found}: pages now sent to ids read from the app; {@code revived}: pages that were skipped for want of one. */
    public record Result(PagePlan.Plan plan, int reads, int found, int revived) {}

    /** A page template with variables, as a pattern over paths up to its last variable. */
    record Shape(String page, String method, String template, String prefix, Pattern pattern, List<String> vars) {
        static Shape of(String page) {
            String method = page.substring(0, page.indexOf(' '));
            String template = page.substring(page.indexOf(' ') + 1);
            Matcher m = PagePlan.VAR.matcher(template);
            StringBuilder re = new StringBuilder("^");
            List<String> vars = new ArrayList<>();
            int at = 0;
            int end = -1;
            while (m.find()) {
                re.append(Pattern.quote(template.substring(at, m.start()))).append("([A-Za-z0-9._~%-]+)");
                vars.add(m.group(1).strip());
                at = m.end();
                end = m.end();
            }
            if (vars.isEmpty()) return null;
            re.append("(?:[/?#].*)?$");
            return new Shape(page, method, template, template.substring(0, end), Pattern.compile(re.toString()), List.copyOf(vars));
        }

        Map<String, String> match(String path, Set<String> literals) {
            Matcher m = pattern.matcher(path);
            if (!m.matches()) return null;
            Map<String, String> b = new LinkedHashMap<>();
            for (int i = 0; i < vars.size(); i++) {
                String v = m.group(i + 1);
                if (literals.contains(v)) return null; // "/a/new" is a page, not the id "new"
                if (vars.get(i).toLowerCase(Locale.ROOT).endsWith("id") && v.chars().noneMatch(Character::isDigit)) return null;
                b.put(vars.get(i), v);
            }
            return b;
        }

        String fill(Map<String, String> b) {
            Matcher m = PagePlan.VAR.matcher(template);
            StringBuilder out = new StringBuilder();
            while (m.find()) m.appendReplacement(out, Matcher.quoteReplacement(b.get(m.group(1).strip())));
            m.appendTail(out);
            return out.toString();
        }
    }

    static final Pattern LINK = Pattern.compile("(?i)(?:href|src|action)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)')");

    public static Result discover(PagePlan.Plan plan, Fetch fetch) {
        List<Shape> shapes = new ArrayList<>();
        Set<String> literals = new HashSet<>();
        List<String> seeds = new ArrayList<>();
        for (PagePlan.Planned p : plan.pages()) {
            Shape s = Shape.of(p.page());
            if (s != null) shapes.add(s);
            else if (p.method().equals("GET")) seeds.add(p.path());
            literals(p.page(), literals);
        }
        for (PagePlan.Skipped k : plan.skipped()) {
            literals(k.page(), literals);
            if (k.needsIds() && k.page().startsWith("GET ")) {
                Shape s = Shape.of(k.page());
                if (s != null) shapes.add(s);
            }
        }
        if (shapes.isEmpty()) return new Result(plan, 0, 0, 0);

        Map<String, LinkedHashSet<Map<String, String>>> byPage = new LinkedHashMap<>();
        for (Shape s : shapes) byPage.put(s.page(), new LinkedHashSet<>());
        Map<String, Integer> followed = new LinkedHashMap<>();
        Deque<String> queue = new ArrayDeque<>(seeds);
        Set<String> seen = new HashSet<>(seeds);
        int reads = 0;
        while (!queue.isEmpty() && reads < MAX_FETCHES) {
            String path = queue.poll();
            Got g = fetch.get(path);
            reads++;
            if (g == null) continue;
            List<String> links = links(g, path);
            for (String link : links) {
                for (Shape s : shapes) {
                    Map<String, String> b = s.match(link, literals);
                    if (b == null) continue;
                    LinkedHashSet<Map<String, String>> set = byPage.get(s.page());
                    if (set.size() >= MAX_IDS || !set.add(b)) continue;
                    // read the page itself for a few ids, to find the ids nested under it
                    if (s.method().equals("GET") && s.template().equals(s.prefix()) && followed.merge(s.page(), 1, Integer::sum) <= FOLLOW_PER_PAGE) {
                        String next = s.fill(b);
                        if (seen.add(next)) queue.add(next);
                    }
                }
            }
            for (Shape s : shapes) jsonIds(g, path, s, literals, byPage.get(s.page()));
        }

        List<PagePlan.Planned> pages = new ArrayList<>();
        int found = 0;
        for (PagePlan.Planned p : plan.pages()) {
            Set<Map<String, String>> b = byPage.get(p.page());
            if (b == null || b.isEmpty()) {
                pages.add(p);
                continue;
            }
            Shape s = Shape.of(p.page());
            pages.add(p.withPaths(b.stream().map(s::fill).toList(), PagePlan.FROM_APP));
            found++;
        }
        List<PagePlan.Skipped> skipped = new ArrayList<>();
        int revived = 0;
        for (PagePlan.Skipped k : plan.skipped()) {
            Set<Map<String, String>> b = k.needsIds() ? byPage.get(k.page()) : null;
            if (b == null || b.isEmpty()) {
                skipped.add(k);
                continue;
            }
            Shape s = Shape.of(k.page());
            List<String> all = b.stream().map(s::fill).toList();
            pages.add(new PagePlan.Planned(k.page(), "GET", all.get(0), null, false, all, PagePlan.FROM_APP));
            found++;
            revived++;
        }
        return new Result(new PagePlan.Plan(List.copyOf(pages), List.copyOf(skipped), plan.warnings()), reads, found, revived);
    }

    static void literals(String page, Set<String> out) {
        String t = page.substring(page.indexOf(' ') + 1);
        for (String seg : t.split("/")) if (!seg.isEmpty() && !seg.contains("{")) out.add(seg);
    }

    /** The paths the answer links to (resolved against {@code from}), and a redirect's target. */
    static List<String> links(Got g, String from) {
        List<String> out = new ArrayList<>();
        URI base = URI.create("http://app" + (from.startsWith("/") ? from : "/" + from));
        if (g.location() != null) add(out, base, g.location());
        if (g.body() != null) {
            Matcher m = LINK.matcher(g.body());
            while (m.find()) add(out, base, m.group(1) != null ? m.group(1) : m.group(2));
        }
        return out;
    }

    private static void add(List<String> out, URI base, String link) {
        String l = link.strip().replace("&amp;", "&");
        if (l.isEmpty() || l.startsWith("#") || l.regionMatches(true, 0, "javascript:", 0, 11) || l.regionMatches(true, 0, "mailto:", 0, 7)) return;
        try {
            URI u = base.resolve(l);
            if (u.getRawPath() != null && !u.getRawPath().isEmpty()) out.add(u.getRawPath());
        } catch (IllegalArgumentException e) {
            // not a link
        }
    }

    static final ObjectMapper JSON = new ObjectMapper();

    /** A JSON list read at {@code /a} gives ids for {@code /a/{id}}: the "id" field of each object (a bare list, or the first list field). */
    static void jsonIds(Got g, String path, Shape s, Set<String> literals, Set<Map<String, String>> into) {
        if (g.body() == null || g.contentType() == null || !g.contentType().toLowerCase(Locale.ROOT).contains("json")) return;
        if (s.vars().size() != 1 || !s.prefix().equals(stripQuery(path) + "/{" + s.vars().get(0) + "}")) return;
        try {
            JsonNode n = JSON.readTree(g.body());
            if (n.isObject()) {
                JsonNode list = null;
                for (JsonNode v : n) if (list == null && v.isArray()) list = v;
                if (list != null) n = list;
            }
            if (!n.isArray()) return;
            for (JsonNode e : n) {
                if (into.size() >= MAX_IDS) return;
                JsonNode id = e.get("id");
                if (id == null || !(id.isIntegralNumber() || id.isTextual())) continue;
                String v = id.asText();
                if (!v.matches("[A-Za-z0-9._~-]+") || literals.contains(v)) continue;
                into.add(Map.of(s.vars().get(0), v));
            }
        } catch (IOException e) {
            // not JSON after all
        }
    }

    private static String stripQuery(String p) {
        int q = p.indexOf('?');
        return q < 0 ? p : p.substring(0, q);
    }

    /** Reads the app over HTTP: GET only, to the verified address only, no redirects followed, short timeouts. */
    public static Fetch http(VerifiedTarget target, RequestAuth auth) {
        HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER).proxy(HttpClient.Builder.NO_PROXY)
                .connectTimeout(Duration.ofSeconds(5)).build();
        return path -> {
            try {
                HttpRequest.Builder b = HttpRequest.newBuilder(target.resolve(path)).timeout(Duration.ofSeconds(10)).GET()
                        .header("Accept", "text/html,application/json;q=0.9,*/*;q=0.5");
                auth.apply(b);
                HttpResponse<InputStream> r = client.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
                String body;
                try (InputStream in = r.body()) {
                    byte[] bytes = in.readNBytes(MAX_BODY);
                    body = r.statusCode() / 100 == 2 ? new String(bytes, StandardCharsets.UTF_8) : null;
                }
                return new Got(r.statusCode(), r.headers().firstValue("Content-Type").orElse(null), body,
                        r.statusCode() / 100 == 3 ? r.headers().firstValue("Location").orElse(null) : null);
            } catch (IOException | AngioException | IllegalArgumentException e) {
                return null;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        };
    }
}
