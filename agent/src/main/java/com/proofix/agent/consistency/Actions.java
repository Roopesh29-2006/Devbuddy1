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
 * actions:
 *   - name: buy
 *     request: POST /buy/1
 *     form: {amount: 1}                         or json: {...}; "{person}" becomes 1 or 2
 *     from: /product/1                          the page with the form: its hidden fields are sent too
 *     needs: [sign up]                          done first, by the same person
 *   - {name: sign up, request: POST /signup, from: /signup, form: {...}, only_prepares: true}
 * </pre>
 * Never a password or a cookie of a real account: this file is not secret.
 */
public record Actions(Login login, List<Action> all) {

    public record Login(String page, String members) {}

    public record Action(String name, String method, String path, Map<String, String> form, String json, String from, List<String> needs, boolean onlyPrepares) {}

    /** Two actions that are done at the same moment; the same one twice too. */
    public record Pair(Action a, Action b) {
        public String name() {
            return a.name() + " + " + b.name();
        }
    }

    private static final Pattern REQUEST = Pattern.compile("(GET|POST|PUT|PATCH|DELETE) (/\\S*)");
    private static final Set<String> KEYS = Set.of("name", "request", "form", "json", "from", "needs", "only_prepares");

    public static Actions read(Path file) throws Unusable {
        try {
            return parse(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new Unusable("the actions file can't be read");
        }
    }

    public static Actions parse(String text) throws Unusable {
        if (!(Rules.yaml(text) instanceof Map<?, ?> top) || !(top.get("actions") instanceof List<?> list) || list.isEmpty()) throw new Unusable("the actions file needs a list named \"actions\"");
        for (Object k : top.keySet()) if (!Set.of("login", "actions").contains(String.valueOf(k))) throw new Unusable("the actions file: unknown word \"" + k + "\"");
        Login login = null;
        if (top.get("login") != null) {
            if (!(top.get("login") instanceof Map<?, ?> l) || !l.keySet().equals(Set.of("page", "members"))) throw new Unusable("login needs a page and a members page, and nothing else");
            login = new Login(path(l.get("page"), "login"), path(l.get("members"), "login"));
        }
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
            out.add(new Action(name, request.group(1), path(request.group(2), name), form, json, m.get("from") == null ? null : path(m.get("from"), name), List.copyOf(needs), Boolean.TRUE.equals(m.get("only_prepares"))));
        }
        Set<String> before = new java.util.HashSet<>();
        for (Action a : out) before.add(a.name());
        for (Action a : out) for (String n : a.needs()) if (!before.contains(n) || n.equals(a.name())) throw new Unusable("the action \"" + a.name() + "\" needs \"" + n + "\", which is not another action");
        Actions all = new Actions(login, List.copyOf(out));
        for (Action a : out) all.first(a, new ArrayList<>());
        if (all.pairs().isEmpty()) throw new Unusable("every action only prepares, so there is nothing to check");
        return all;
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

    public List<Pair> pairs() {
        List<Action> tested = all.stream().filter(a -> !a.onlyPrepares()).toList();
        List<Pair> out = new ArrayList<>();
        for (int i = 0; i < tested.size(); i++) for (int k = i; k < tested.size(); k++) out.add(new Pair(tested.get(i), tested.get(k)));
        return out;
    }
}
