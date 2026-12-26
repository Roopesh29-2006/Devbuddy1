package com.proofix.agent.polyglot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.proofix.runner.angio.AngioException;
import com.proofix.runner.angio.LoopbackGuard;
import com.proofix.runner.polyglot.PolyglotEndpoint;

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
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Real addresses for pages that need a name or a number ({@code /<event>/schedule}): the links the app's own pages
 * show, and the names in its JSON lists ({@code /articles} for {@code /articles/:slug}). Opens reading pages only (GET), on this computer only, follows no redirects, and never opens a page whose
 * name says it does something ({@link #ACTS}), because a careless app may do it on GET.
 */
public final class RealAddresses {

    static final int MOST_PAGES = 150;
    static final Duration MOST_TIME = Duration.ofSeconds(30);
    private static final Duration ONE_PAGE = Duration.ofSeconds(5);
    private static final int MOST_BYTES = 2 * 1024 * 1024;
    /** Other links of the same page to try when the first one leads nowhere. */
    private static final int TRIES = 3;

    /** Words in an address that say opening it may change something. */
    private static final Set<String> ACTS = Set.of("logout", "signout", "logoff", "signoff", "delete", "remove", "destroy", "purge", "clear", "empty", "reset",
            "cancel", "confirm", "activate", "activation", "deactivate", "enable", "disable", "toggle", "accept", "reject", "approve", "decline",
            "withdraw", "discard", "send", "resend", "subscribe", "unsubscribe", "publish", "unpublish", "release", "lock", "unlock", "join", "leave",
            "start", "stop", "restart", "run", "sync", "import", "refresh", "vote", "like", "star", "unstar", "follow", "unfollow", "buy", "pay",
            "add", "create", "generate", "archive", "restore", "reorder", "move", "apply", "invite", "uninvite", "retract", "revoke",
            "hide", "unhide", "mark", "set", "update", "save", "copy", "clone", "demo", "autosave", "impersonate", "switch");

    private static final Pattern LINK = Pattern.compile("(?i)\\bhref\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s\"'>]+))|<loc>\\s*([^<\\s]+)\\s*</loc>");
    private static final Pattern VARIABLE = Pattern.compile("<[^<>/]*>|\\{[^{}/]*}|(?<=/):\\w+");
    private static final Pattern WHOLE = Pattern.compile("<(?:[^<>:]*:)?(\\w+)>|\\{(\\w+)}|:(\\w+)\\??");
    /** Names that mean something else on every page; any other name ("event") is the same thing everywhere. */
    private static final Set<String> GENERIC = Set.of("id", "pk", "slug", "name", "code", "key", "token", "path", "page", "uuid", "uid", "number",
            "type", "format", "year", "month", "day", "num", "index", "hash", "title", "version", "lang", "language", "value");
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Map<String, String> found;
    private final int needed;

    private RealAddresses(Map<String, String> found, int needed) {
        this.found = Map.copyOf(found);
        this.needed = needed;
    }

    public static final RealAddresses NONE = new RealAddresses(Map.of(), 0);

    /** The real address of a page of the page list, or null when no link to it was found. */
    public String of(String page) {
        return found.get(page);
    }

    public int found() {
        return found.size();
    }

    /** Reading pages whose address has a variable part. */
    public int needed() {
        return needed;
    }

    public static boolean needsOne(String page) {
        return VARIABLE.matcher(page).find();
    }

    /** "log-out" and "sign_out": two words that do something only together. */
    private static final Pattern OUT = Pattern.compile("(?<![a-z])(?:log|sign)[^a-z]+(?:out|off)(?![a-z])");

    /** What a person reads about a page that DevBuddy never opens. */
    public static final String MAY_CHANGE = "Skipped: opening it may change something";

    /** Whether a page of the page list says it does something; the names of its variable parts say nothing. */
    public static boolean pageActs(String page) {
        return acts(VARIABLE.matcher(page).replaceAll("1"));
    }

    private static final Set<String> LEAVES = Set.of("logout", "signout", "logoff", "signoff");

    /** Whether a page ends the login: never opened, not even on purpose. */
    public static boolean logsOut(String page) {
        String a = VARIABLE.matcher(page).replaceAll("1").split("[?#]", 2)[0].toLowerCase(Locale.ROOT);
        if (OUT.matcher(a).find()) return true;
        for (String word : a.split("[^a-z]+")) if (LEAVES.contains(word)) return true;
        return false;
    }

    public static boolean acts(String address) {
        if (OUT.matcher(address.toLowerCase(Locale.ROOT)).find()) return true;
        for (String word : address.toLowerCase(Locale.ROOT).split("[^a-z]+")) if (ACTS.contains(word) || word.startsWith("check")) return true;
        return false;
    }

    public static RealAddresses find(String baseUrl, List<PolyglotEndpoint> pages) throws AngioException {
        return find(baseUrl, pages, null);
    }

    /** {@code login}: the test account that opens the pages; null: nobody. */
    public static RealAddresses find(String baseUrl, List<PolyglotEndpoint> pages, TestLogin login) throws AngioException {
        LoopbackGuard.check(baseUrl);
        List<PolyglotEndpoint> reading = pages.stream().filter(p -> p.method().equalsIgnoreCase("GET")).toList();
        Set<String> open = new HashSet<>();
        for (PolyglotEndpoint p : reading) if (needsOne(p.path())) open.add(p.path());
        if (open.isEmpty()) return NONE;
        Search s = new Search(baseUrl.replaceAll("/+$", ""), reading, login);
        s.run();
        Map<String, String> out = new LinkedHashMap<>();
        for (String page : open) {
            String a = acts(page) ? null : s.address(page);
            if (a != null) out.put(page, a);
        }
        return new RealAddresses(out, open.size());
    }

    private static final class Search {
        private final String base;
        private final URI root;
        private final List<PolyglotEndpoint> pages;
        private final Deque<String> next = new ArrayDeque<>();
        private final Set<String> seen = new HashSet<>();
        private final Map<String, Integer> tries = new HashMap<>();
        /** A page that answered at this address. */
        private final Map<String, String> works = new LinkedHashMap<>();
        /** The beginning of a page's address up to a variable part, and the same with real values: "/<event>" and "/democon". */
        private final Map<String, String> begins = new HashMap<>();
        /** A variable part's name and a real value: "event" and "democon". */
        private final Map<String, String> names = new HashMap<>();

        private final TestLogin login;

        Search(String base, List<PolyglotEndpoint> pages, TestLogin login) {
            this.login = login;
            this.base = base;
            this.root = URI.create(base + "/");
            this.pages = pages;
        }

        void run() {
            for (PolyglotEndpoint p : pages) if (!needsOne(p.path()) && !acts(p.path()) && seen.add(p.path())) next.add(p.path());
            if (seen.add("/")) next.addFirst("/");
            long until = System.nanoTime() + MOST_TIME.toNanos();
            try (HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER)
                    .proxy(HttpClient.Builder.NO_PROXY).build()) {
                Set<String> guessed = new HashSet<>();
                for (int n = 0; n < MOST_PAGES && System.nanoTime() < until; n++) {
                    if (next.isEmpty()) guess(guessed);
                    String address = next.poll();
                    if (address == null) return;
                    open(http, address);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        /** Pages nobody links to, whose beginning is known from another page: "/democon/export" from "/democon/". */
        private void guess(Set<String> guessed) {
            for (PolyglotEndpoint p : pages) {
                if (!needsOne(p.path()) || works.containsKey(p.path()) || acts(p.path()) || !guessed.add(p.path())) continue;
                String a = address(p.path());
                if (a != null && seen.add(a)) next.add(a);
            }
        }

        private void open(HttpClient http, String address) throws InterruptedException {
            byte[] body;
            String type;
            try {
                URI to = URI.create(base + address);
                HttpRequest.Builder q = HttpRequest.newBuilder(to).timeout(ONE_PAGE).GET();
                if (login != null) login.apply(q, to);
                HttpResponse<InputStream> r = http.send(q.build(), HttpResponse.BodyHandlers.ofInputStream());
                if (login != null) login.learn(to, r.headers());
                try (InputStream in = r.body()) {
                    int code = r.statusCode();
                    if (code >= 300 && code < 400) {
                        r.headers().firstValue("Location").ifPresent(l -> link(address, l));
                    }
                    if (code < 200 || code >= 300) return;
                    type = r.headers().firstValue("Content-Type").orElse("");
                    body = type.matches("(?i).*(html|json|xml|text/plain).*") ? in.readNBytes(MOST_BYTES) : new byte[0];
                }
            } catch (IOException | IllegalArgumentException e) {
                return;
            }
            PolyglotEndpoint page = TracedCheck.page(pages, "GET", address);
            if (page != null && needsOne(page.path())) {
                works.putIfAbsent(page.path(), address);
                learn(page.path(), address);
            }
            String text = new String(body, StandardCharsets.UTF_8);
            if (type.toLowerCase(Locale.ROOT).contains("json")) {
                try {
                    JsonNode json = JSON.readTree(text);
                    strings(address, json, 0);
                    values(address.replaceAll("/+$", ""), json, 0);
                } catch (IOException e) {
                    // not JSON after all
                }
                return;
            }
            Matcher m = LINK.matcher(text);
            while (m.find()) {
                for (int g = 1; g <= 4; g++) if (m.group(g) != null) link(address, m.group(g));
            }
        }

        private void strings(String from, JsonNode n, int depth) {
            if (n == null || depth > 20) return;
            if (n.isTextual()) {
                String s = n.asText();
                if (s.length() < 500 && (s.startsWith("/") || s.startsWith("http://") || s.startsWith("https://"))) link(from, s);
                return;
            }
            for (JsonNode x : n) strings(from, x, depth + 1);
        }

        /** The fields of a JSON answer that are named like a page's variable part: "slug" in "/articles" for "/articles/:slug". */
        private void values(String list, JsonNode n, int depth) {
            if (n == null || depth > 20) return;
            if (n.isObject()) {
                for (PolyglotEndpoint p : pages) {
                    if (!needsOne(p.path())) continue;
                    String[] parts = p.path().split("/", -1);
                    for (int i = 1; i < parts.length; i++) {
                        String variable = variable(parts[i]);
                        if (variable == null) continue;
                        if (name(parts[i]) != null) {
                            String v = value(n.get(variable));
                            if (v != null) names.putIfAbsent(variable, v);
                        }
                        if (!String.join("/", java.util.Arrays.copyOf(parts, i)).equals(list)) continue;
                        String v = value(n.get(variable));
                        if (v == null && variable.toLowerCase(Locale.ROOT).endsWith("id")) v = value(n.get("id"));
                        if (v == null) continue;
                        begins.putIfAbsent(String.join("/", java.util.Arrays.copyOf(parts, i + 1)), list + "/" + v);
                        if (i == parts.length - 1) link(list, base + list + "/" + v);
                    }
                }
            }
            for (JsonNode x : n) values(list, x, depth + 1);
        }

        private static String value(JsonNode n) {
            if (n == null || !n.isTextual() && !n.isIntegralNumber()) return null;
            return n.asText().matches("[A-Za-z0-9][A-Za-z0-9._~-]{0,99}") && !acts(n.asText()) ? n.asText() : null;
        }

        private static String variable(String part) {
            Matcher m = WHOLE.matcher(part);
            return !m.matches() ? null : m.group(1) != null ? m.group(1) : m.group(2) != null ? m.group(2) : m.group(3);
        }

        /** Remembers a link to a page that still needs an address, to be opened later. */
        private void link(String from, String text) {
            String path;
            try {
                URI u = URI.create(base + from).resolve(text.strip().replace("&amp;", "&"));
                if (!"http".equalsIgnoreCase(u.getScheme()) && !"https".equalsIgnoreCase(u.getScheme()) || u.getPort() != root.getPort()) return;
                LoopbackGuard.check(u.getScheme() + "://" + u.getRawAuthority());
                path = u.getRawPath();
            } catch (IllegalArgumentException | AngioException e) {
                return;
            }
            if (path == null || !path.startsWith("/") || path.contains("//") || path.contains("%") || path.length() > 300 || acts(path)) return;
            PolyglotEndpoint page = TracedCheck.page(pages, "GET", path);
            if (page == null || !needsOne(page.path()) || acts(page.path()) || works.containsKey(page.path())) return;
            if (seen.contains(path) || tries.merge(page.path(), 1, Integer::sum) > TRIES) return;
            seen.add(path);
            next.add(path);
        }

        private void learn(String page, String address) {
            String[] p = page.split("/", -1);
            String[] a = address.split("/", -1);
            if (p.length != a.length) return; // a part that takes any number of parts
            StringBuilder general = new StringBuilder();
            StringBuilder real = new StringBuilder();
            for (int i = 1; i < p.length; i++) {
                general.append('/').append(p[i]);
                real.append('/').append(a[i]);
                if (!needsOne("/" + p[i])) continue;
                begins.putIfAbsent(general.toString(), real.toString());
                String name = name(p[i]);
                if (name != null) names.putIfAbsent(name, a[i]);
            }
        }

        /** The name of a part that is one variable, when it means the same everywhere; else null. */
        private static String name(String part) {
            String n = variable(part);
            return n == null || n.length() < 3 || GENERIC.contains(n.toLowerCase(Locale.ROOT)) ? null : n;
        }

        /** The address that worked, else the one its beginning and its variables' names give, else null. */
        String address(String page) {
            String worked = works.get(page);
            if (worked != null) return worked;
            StringBuilder general = new StringBuilder();
            String real = "";
            String[] p = page.split("/", -1);
            for (int i = 1; i < p.length; i++) {
                general.append('/').append(p[i]);
                if (!needsOne("/" + p[i])) {
                    real += "/" + p[i];
                    continue;
                }
                String begin = begins.get(general.toString());
                String value = name(p[i]) == null ? null : names.get(name(p[i]));
                // a beginning belongs to its own first parts: "/democon/talk/A1" says nothing about another event's talks
                if (begin != null && begin.startsWith(real + "/")) real = begin;
                else if (value != null) real += "/" + value;
                else if (p[i].startsWith(":") && p[i].endsWith("?")) continue; // an optional part
                else return null;
            }
            return real;
        }
    }
}
