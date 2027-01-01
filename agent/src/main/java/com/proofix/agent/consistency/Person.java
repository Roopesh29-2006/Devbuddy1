package com.proofix.agent.consistency;

import com.proofix.agent.consistency.Actions.Action;
import com.proofix.runner.angio.AngioException;
import com.proofix.runner.angio.LoopbackGuard;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * One of the two people of a check, with cookies of their own. [SEC] Cookies and what is typed stay in this object; requests go
 * to the copy only, redirects are not followed.
 */
final class Person {

    /** {@code status} 0: no answer. {@code locked}: the answer itself says that the database refused. Times are {@link System#nanoTime}. */
    record Said(int status, String place, String page, boolean limited, boolean locked, long from, long to) {
        /** The same answer again has the same outcome; numbers in the address may differ. */
        String outcome() {
            return status + (place.isEmpty() ? "" : " " + place);
        }

        /** The outcome and which page it was: an error page may have the same status as the right one. */
        String seen() {
            return outcome() + "|" + page;
        }

        double ms() {
            return (to - from) / 1e6;
        }
    }

    static final String LOCKED = "(?is).*database (table )?is locked.*";
    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** PostgreSQL ended one of two requests that were in each other's way. */
    static final String CONFLICT = "(?is).*(deadlock detected|could not serialize access|could not obtain lock|canceling statement due to lock timeout).*";

    private final URI base;
    private final String refused;
    private final java.util.function.Consumer<String> hide;
    private final int number;
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).proxy(HttpClient.Builder.NO_PROXY).build();
    private Map<String, String> cookies = new LinkedHashMap<>();

    Person(String baseUrl, int number) throws AngioException {
        this(baseUrl, number, LOCKED, s -> { });
    }

    /** {@code refused}: what an answer says when the database refused the overlap. {@code hide} hears every token before it is sent. */
    Person(String baseUrl, int number, String refused, java.util.function.Consumer<String> hide) throws AngioException {
        this.hide = hide;
        this.refused = refused;
        this.base = LoopbackGuard.check(baseUrl);
        this.number = number;
    }

    synchronized Map<String, String> cookies() {
        return new LinkedHashMap<>(cookies);
    }

    synchronized void cookies(Map<String, String> saved) {
        cookies = new LinkedHashMap<>(saved);
    }

    /** The request of {@code a} for this person, with the hidden fields its page has now. Sent only by {@link #send}. */
    HttpRequest prepare(Action a) throws InterruptedException, IOException {
        Map<String, String> fields = new LinkedHashMap<>();
        String html = a.from() == null ? "" : page(fill(a.from()));
        if (a.from() != null) fields.putAll(hidden(html, a));
        if (a.form() != null) a.form().forEach((k, v) -> fields.put(k, fill(v)));
        HttpRequest.Builder b = HttpRequest.newBuilder(base.resolve(fill(a.path()))).timeout(LIMIT);
        if (a.from() != null) b.header("Referer", base.resolve(fill(a.from())).toString());
        if (a.token() != null) b.header(a.token().header(), token(html, a.token().named()));
        HttpRequest.BodyPublisher body = HttpRequest.BodyPublishers.noBody();
        if (a.json() != null) {
            b.header("Content-Type", "application/json");
            body = HttpRequest.BodyPublishers.ofString(fill(a.json()));
        } else if (!a.method().equals("GET") && (a.form() != null || !fields.isEmpty())) {
            b.header("Content-Type", "application/x-www-form-urlencoded");
            body = HttpRequest.BodyPublishers.ofString(fields.entrySet().stream().map(e -> code(e.getKey()) + "=" + code(e.getValue())).collect(Collectors.joining("&")));
        }
        Map<String, String> mine = cookies();
        if (!mine.isEmpty()) b.header("Cookie", mine.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).collect(Collectors.joining("; ")));
        return b.method(a.method(), body).build();
    }

    Said send(HttpRequest request) throws InterruptedException {
        long from = System.nanoTime();
        try {
            HttpResponse<String> r = http.send(request, HttpResponse.BodyHandlers.ofString());
            long to = System.nanoTime();
            learn(r);
            String place = r.headers().firstValue("Location").map(l -> l.replaceFirst("^https?://[^/]*", "").replaceFirst("[?#].*", "").replaceAll("\\d+", "#")).orElse("");
            boolean limited = r.statusCode() == 429 || r.statusCode() == 503 && r.headers().firstValue("Retry-After").isPresent();
            return new Said(r.statusCode(), place, r.statusCode() / 100 == 3 ? "" : page(r), limited, r.statusCode() != 429 && r.body().length() < 5_000_000 && r.statusCode() >= 500 && r.body().matches(refused), from, to);
        } catch (IOException e) {
            return new Said(0, "", "", false, false, from, System.nanoTime());
        }
    }

    /** What tells one page from another: the title, the names in JSON, or a short text; without numbers. */
    private static String page(HttpResponse<String> r) {
        String type = r.headers().firstValue("Content-Type").orElse("").toLowerCase(java.util.Locale.ROOT);
        String what = "";
        if (r.body().length() > 5_000_000) return what;
        if (type.contains("html") && r.body().toLowerCase(java.util.Locale.ROOT).contains("<title")) {
            what = Jsoup.parse(r.body()).title();
        } else if (type.contains("json")) {
            try {
                var names = new java.util.TreeSet<String>();
                new com.fasterxml.jackson.databind.ObjectMapper().readTree(r.body()).fieldNames().forEachRemaining(names::add);
                what = names.toString();
            } catch (IOException e) {
                what = "not JSON";
            }
        } else if (r.body().length() < 300) {
            what = r.body();
        }
        return what.replaceAll("\\d+", "#").strip();
    }

    /** {@code r} with the cookies this person has now. */
    HttpRequest fresh(HttpRequest r) {
        HttpRequest.Builder b = HttpRequest.newBuilder(r, (name, value) -> !name.equalsIgnoreCase("Cookie"));
        Map<String, String> mine = cookies();
        if (!mine.isEmpty()) b.header("Cookie", mine.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).collect(Collectors.joining("; ")));
        return b.build();
    }

    /** Opens a page as a browser does, with the redirects to other pages of the app; {@code status} 0: no answer. */
    Said open(String path) throws InterruptedException {
        long from = System.nanoTime();
        try {
            return new Said(get(fill(path)).statusCode(), "", "", false, false, from, System.nanoTime());
        } catch (IOException e) {
            return new Said(0, "", "", false, false, from, System.nanoTime());
        }
    }

    private String page(String path) throws IOException, InterruptedException {
        return get(path).body();
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        for (int hop = 0; hop < 5; hop++) {
            HttpRequest.Builder b = HttpRequest.newBuilder(base.resolve(path)).timeout(LIMIT);
            Map<String, String> mine = cookies();
            if (!mine.isEmpty()) b.header("Cookie", mine.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).collect(Collectors.joining("; ")));
            HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            learn(r);
            String to = r.headers().firstValue("Location").orElse(null);
            if (r.statusCode() < 300 || r.statusCode() >= 400 || to == null) return r;
            URI next = base.resolve(path).resolve(to);
            if (!base.getRawAuthority().equals(next.getRawAuthority())) throw new IOException("the page sends visitors to another address");
            path = next.getRawPath() + (next.getRawQuery() == null ? "" : "?" + next.getRawQuery());
        }
        throw new IOException("the page sends visitors round in a circle");
    }

    /** A value that the app gave this person: in a cookie, a hidden field, a meta tag or a script of the page. [SEC] It is never named in a message. */
    private String token(String html, String named) throws IOException {
        Document doc = Jsoup.parse(html);
        String value = cookies().get(named);
        if (value == null) value = doc.select("input[name]").stream().filter(e -> e.attr("name").equals(named)).map(e -> e.attr("value")).findFirst().orElse(null);
        if (value == null) value = doc.select("meta[name]").stream().filter(e -> e.attr("name").equals(named)).map(e -> e.attr("content")).findFirst().orElse(null);
        if (value == null) {
            var script = java.util.regex.Pattern.compile("(?<![\\w.-])" + java.util.regex.Pattern.quote(named) + "[\"']?\\s*[:=]\\s*[\"']([^\"'\\s]+)[\"']").matcher(html);
            if (script.find()) value = script.group(1);
        }
        if (value == null || !value.matches("[\\x21-\\x7e]{1,2000}")) throw new NoToken("the page has no value named " + named + ", which the request needs");
        hide.accept(value);
        return value;
    }

    /** The message is safe to show. */
    static final class NoToken extends IOException {
        NoToken(String why) {
            super(why);
        }
    }

    /** The hidden fields of the form that sends to the action's address, or of the only form. */
    private Map<String, String> hidden(String html, Action a) {
        Document doc = Jsoup.parse(html, base.resolve(fill(a.from())).toString());
        String to = fill(a.path()).replaceFirst("[?#].*", "");
        Element form = null;
        for (Element f : doc.select("form")) {
            String at = f.attr("action").isBlank() ? base.resolve(fill(a.from())).getPath() : URI.create(f.absUrl("action").replace(" ", "%20")).getPath();
            if (to.equals(at) && (a.form() == null || form == null || holds(f, a) > holds(form, a))) form = f;
        }
        Map<String, String> out = new LinkedHashMap<>();
        if (form != null) for (Element e : form.select("input[type=hidden][name]")) out.put(e.attr("name"), e.attr("value"));
        return out;
    }

    /** More than one form may send to the same address: the one with the action's own fields is meant. */
    private static long holds(Element form, Action a) {
        return a.form().keySet().stream().filter(n -> form.select("[name]").stream().anyMatch(e -> e.attr("name").equals(n))).count();
    }

    private String fill(String s) {
        return s.replace("{person}", String.valueOf(number));
    }

    private static String code(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private synchronized void learn(HttpResponse<?> r) {
        for (String line : r.headers().allValues("Set-Cookie")) {
            String first = line.split(";", 2)[0];
            int is = first.indexOf('=');
            if (is <= 0) continue;
            String name = first.substring(0, is).strip();
            if (line.matches("(?i).*;\\s*max-age=(0|-\\d+)\\s*(;.*|$)")) cookies.remove(name);
            else cookies.put(name, first.substring(is + 1).strip());
        }
    }

    @Override
    public String toString() {
        return "Person " + number;
    }
}
