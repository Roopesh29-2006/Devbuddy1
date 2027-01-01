package com.proofix.agent.consistency;

import com.proofix.agent.consistency.Rules.Unusable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The actions file: named requests of the app, which the person can read and edit.
 *
 * <pre>
 * login: {page: /login, members: /profile}      optional: two test accounts are asked for when the check starts
 * personal: [basket, profile]                   optional: things every customer has of their own
 * shared: [stock, coupons]                      and things all customers have together
 * next_page: /profile                           optional: an ordinary page that is opened after every try, before the verdict
 * pairs:                                        optional: exactly these are checked, and no others
 *   - {first: buy, second: buy, customers: 1}   1: one customer does both; 2: two customers
 * normal:                                       optional: pairs that the person called normal; not run, but named
 *   - {first: buy, second: look, customers: 2}
 * actions:
 *   - name: buy
 *     touches: [basket, stock]                  what it changes, from the two lists; left out: not known
 *     buys: true                                checked with one customer and with two
 *     request: POST /buy/1
 *     form: {amount: 1}                         or json: {...}; "{person}" becomes 1 or 2
 *     from: /product/1                          the page with the form: its hidden fields are sent too
 *     needs: [sign up]                          done first, by the same person
 *     token: {header: X-Token, named: token}    a secret of the page "from" that the app wants in a header
 *   - {name: sign up, request: POST /signup, from: /signup, form: {...}, only_prepares: true}
 * </pre>
 * Never a password or a cookie of a real account: this file is not secret.
 */
public record Actions(Login login, List<Action> all, Set<String> personal, String nextPage, List<Check> exact, List<Check> normal) {

    public record Login(String page, String members) {}

    public record Action(String name, String method, String path, Map<String, String> form, String json, String from, List<String> needs, boolean onlyPrepares,
                         List<String> touches, boolean buys, Token token) {
        /** {@code touches} null: the file doesn't say. */
        public Action(String name, String method, String path, Map<String, String> form, String json, String from, List<String> needs, boolean onlyPrepares) {
            this(name, method, path, form, json, from, needs, onlyPrepares, null, false, null);
        }
    }

    /** {@code named}: a cookie, a hidden field, a meta tag or a value in a script of the page {@code from}, sent as the header {@code header}. */
    public record Token(String header, String named) {}

    /** One pair, done by the same customer or by two. {@code why}: why it is checked although the file says the two share nothing, else null. */
    public record Check(Pair pair, boolean same, String why) {
        public String name() {
            return pair.name() + (same ? " (same customer)" : " (two customers)");
        }
    }

    /** Two actions that are done at the same moment; the same one twice too. */
    public record Pair(Action a, Action b) {
        public String name() {
            return a.name() + " + " + b.name();
        }
    }

    /** Pages that change something on purpose when they are only opened. */
    private static final Pattern CHANGES = Pattern.compile("(?i).*[/_.=-](log-?out|sign-?out|log-?off|delete|remove|unsubscribe|cancel|confirm)([/_.?&=-].*|$)");
    private static final Pattern REQUEST = Pattern.compile("(GET|POST|PUT|PATCH|DELETE) (/\\S*)");
    private static final Set<String> KEYS = Set.of("name", "request", "form", "json", "from", "needs", "only_prepares", "touches", "buys", "token", "group");

    public static Actions read(Path file) throws Unusable {
        try {
            return parse(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new Unusable("the actions file can't be read");
        }
    }

    public static Actions parse(String text) throws Unusable {
        if (!(Rules.yaml(text) instanceof Map<?, ?> top) || !(top.get("actions") instanceof List<?> list) || list.isEmpty()) throw new Unusable("the actions file needs a list named \"actions\"");
        for (Object k : top.keySet()) if (!Set.of("login", "actions", "personal", "shared", "next_page", "pairs", "normal").contains(String.valueOf(k))) throw new Unusable("the actions file: unknown word \"" + k + "\"");
        Login login = null;
        if (top.get("login") != null) {
            if (!(top.get("login") instanceof Map<?, ?> l) || !l.keySet().equals(Set.of("page", "members"))) throw new Unusable("login needs a page and a members page, and nothing else");
            login = new Login(path(l.get("page"), "login"), path(l.get("members"), "login"));
        }
        Set<String> personal = things(top.get("personal"), "personal");
        Set<String> shared = things(top.get("shared"), "shared");
        for (String s : personal) if (shared.contains(s)) throw new Unusable("\"" + s + "\" is both personal and shared");
        String next = top.get("next_page") == null ? null : path(top.get("next_page"), "next_page");
        if (next != null && CHANGES.matcher(next).matches()) throw new Unusable("next_page must be an ordinary page; opening " + next + " may change something on purpose");
        List<Action> out = new ArrayList<>();
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m) || !(m.get("name") instanceof String name) || name.isBlank()) throw new Unusable("action " + (out.size() + 1) + " needs a name");
            for (Object k : m.keySet()) if (!KEYS.contains(String.valueOf(k))) throw new Unusable("the action \"" + name + "\": unknown word \"" + k + "\"");
            if (out.stream().anyMatch(x -> x.name().equals(name))) throw new Unusable("two actions are named \"" + name + "\"");
            var request = REQUEST.matcher(String.valueOf(m.get("request")).strip());
            if (!request.matches()) throw new Unusable("the action \"" + name + "\" needs a request such as POST /path");
            Map<String, String> form = null;
            if (m.get("form") instanceof Map<?, ?> f) {
                form = new LinkedHashMap<>();
                for (Map.Entry<?, ?> e : f.entrySet()) form.put(String.valueOf(e.getKey()), e.getValue() == null ? "" : String.valueOf(e.getValue()));
            } else if (m.get("form") != null) throw new Unusable("the action \"" + name + "\": form needs names with values");
            String json = null;
            if (m.get("json") != null) {
                if (form != null) throw new Unusable("the action \"" + name + "\" has both form and json");
                try {
                    json = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(m.get("json"));
                } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                    throw new Unusable("the action \"" + name + "\": json can't be written");
                }
            }
            List<String> needs = new ArrayList<>();
            if (m.get("needs") instanceof List<?> l) l.forEach(x -> needs.add(String.valueOf(x)));
            else if (m.get("needs") != null) throw new Unusable("the action \"" + name + "\": needs is a list of action names");
            // only for the person's page: which part of the app it is
            if (m.get("group") != null && !(m.get("group") instanceof String g && g.strip().matches("\\P{Cntrl}{1,40}"))) throw new Unusable("the action \"" + name + "\": group is one or two words, such as Shopping");
            Set<String> touches = m.get("touches") == null ? null : things(m.get("touches"), "touches of \"" + name + "\"");
            if (touches != null) for (String t : touches) if (!personal.contains(t) && !shared.contains(t)) throw new Unusable("the action \"" + name + "\" touches \"" + t + "\", which is not in the lists personal or shared");
            out.add(new Action(name, request.group(1), path(request.group(2), name), form, json, m.get("from") == null ? null : path(m.get("from"), name), List.copyOf(needs), Boolean.TRUE.equals(m.get("only_prepares")), touches == null ? null : List.copyOf(touches), Boolean.TRUE.equals(m.get("buys")), token(m.get("token"), name)));
        }
        Set<String> before = new java.util.HashSet<>();
        for (Action a : out) before.add(a.name());
        for (Action a : out) for (String n : a.needs()) if (!before.contains(n) || n.equals(a.name())) throw new Unusable("the action \"" + a.name() + "\" needs \"" + n + "\", which is not another action");
        Actions all = new Actions(login, List.copyOf(out), personal, next, exact(top.get("pairs"), out), exact(top.get("normal"), out));
        for (Check k : all.normal()) if (all.exact().isEmpty() || all.exact().contains(k)) throw new Unusable("a pair can't be normal and be run too, and something must be run");
        for (Action a : out) all.first(a, new ArrayList<>());
        if (all.pairs().isEmpty()) throw new Unusable("every action only prepares, so there is nothing to check");
        return all;
    }

    private static Token token(Object o, String name) throws Unusable {
        if (o == null) return null;
        if (!(o instanceof Map<?, ?> m) || !m.keySet().equals(Set.of("header", "named"))) throw new Unusable("the action \"" + name + "\": token needs header and named, and nothing else");
        String header = String.valueOf(m.get("header"));
        String named = String.valueOf(m.get("named"));
        if (!header.matches("(?i)(?!(cookie|host|referer|origin|content-.*|connection)$)[a-z][a-z0-9-]{0,60}") || !named.matches("[A-Za-z_][\\w.-]{0,60}")) {
            throw new Unusable("the action \"" + name + "\": token needs the name of a header such as X-CSRF-Token, and the name of the value on the page");
        }
        return new Token(header, named);
    }

    /** Empty: the file names no pairs. */
    private static List<Check> exact(Object o, List<Action> all) throws Unusable {
        if (o == null) return List.of();
        if (!(o instanceof List<?> l) || l.isEmpty()) throw new Unusable("pairs must be a list such as [{first: a, second: b, customers: 1}]");
        List<Check> out = new ArrayList<>();
        for (Object x : l) {
            if (!(x instanceof Map<?, ?> m) || !m.keySet().equals(Set.of("first", "second", "customers"))) throw new Unusable("a pair needs first, second and customers, and nothing else");
            if (!Set.of(1, 2).contains(m.get("customers"))) throw new Unusable("a pair is done by 1 or by 2 customers");
            Action[] two = new Action[2];
            for (int i = 0; i < 2; i++) {
                String name = String.valueOf(m.get(i == 0 ? "first" : "second"));
                two[i] = all.stream().filter(a -> a.name().equals(name)).findFirst().orElseThrow(() -> new Unusable("a pair names \"" + name + "\", which is not an action"));
                if (two[i].onlyPrepares()) throw new Unusable("a pair names \"" + name + "\", which only prepares");
            }
            Check k = new Check(new Pair(two[0], two[1]), m.get("customers").equals(1), null);
            if (out.contains(k)) throw new Unusable("the pair " + k.name() + " is there twice");
            out.add(k);
        }
        return List.copyOf(out);
    }

    private static Set<String> things(Object o, String where) throws Unusable {
        Set<String> out = new java.util.LinkedHashSet<>();
        if (o == null) return out;
        if (!(o instanceof List<?> l)) throw new Unusable(where + " must be a list of names");
        for (Object x : l) out.add(String.valueOf(x));
        return out;
    }

    private static String path(Object o, String where) throws Unusable {
        if (!(o instanceof String s) || !s.matches("/(?!/)\\S*") || s.contains("\\")) throw new Unusable("\"" + where + "\": an address must be a path of the app, such as /page");
        return s;
    }

    /** What must be done before {@code a}, in order. */
    public List<Action> before(Action a) {
        try {
            return first(a, new ArrayList<>());
        } catch (Unusable e) {
            throw new IllegalStateException(e); // parse checked it
        }
    }

    /** A checksum of the action and of all that is done before it: another one is another try. */
    String definition(Action a) {
        return PostgresReset.sha(before(a) + " " + a);
    }

    private List<Action> first(Action a, List<String> way) throws Unusable {
        if (way.contains(a.name())) throw new Unusable("the needs of \"" + a.name() + "\" go round in a circle");
        way.add(a.name());
        List<Action> out = new ArrayList<>();
        for (String n : a.needs()) {
            Action need = all.stream().filter(x -> x.name().equals(n)).findFirst().orElseThrow();
            for (Action x : first(need, way)) if (!out.contains(x)) out.add(x);
            if (!out.contains(need)) out.add(need);
        }
        way.remove(a.name());
        return out;
    }

    /** How a pair is checked: a personal thing in common needs one customer, a shared thing two. Empty: both say what they touch, and share nothing. */
    public List<Check> checks(Pair p) {
        if (!exact.isEmpty()) return exact.stream().filter(k -> k.pair().equals(p)).toList();
        List<String> a = p.a().touches();
        List<String> b = p.b().touches();
        boolean known = a != null && b != null;
        List<String> common = known ? a.stream().filter(b::contains).toList() : List.of();
        if (known && common.isEmpty()) return List.of();
        boolean all = !known || p.a().buys() || p.b().buys();
        List<Check> out = new ArrayList<>();
        if (all || common.stream().anyMatch(personal::contains)) out.add(new Check(p, true, null));
        if (all || !common.stream().allMatch(personal::contains)) out.add(new Check(p, false, null));
        return out;
    }

    public List<Pair> pairs() {
        if (!exact.isEmpty()) return exact.stream().map(Check::pair).distinct().toList();
        return every();
    }

    /** Every action with itself and every other, whatever the file says. */
    List<Pair> every() {
        List<Action> tested = all.stream().filter(a -> !a.onlyPrepares()).toList();
        List<Pair> out = new ArrayList<>();
        for (int i = 0; i < tested.size(); i++) for (int k = i; k < tested.size(); k++) out.add(new Pair(tested.get(i), tested.get(k)));
        return out;
    }
}
