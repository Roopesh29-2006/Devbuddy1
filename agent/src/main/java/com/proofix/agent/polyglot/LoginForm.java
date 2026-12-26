package com.proofix.agent.polyglot;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The login form of a page, as a browser would send it: the form with exactly one password box, with its hidden fields and
 * its button. A form that makes a new account is never taken for it, and in any doubt nothing is sent.
 */
final class LoginForm {

    static final String CAPTCHA = "This login has a captcha. DevBuddy can't pass it.";

    /** {@code form} is null when there is none to use, and {@code why} says so. */
    record Found(LoginForm form, String why) {
        @Override
        public String toString() {
            return "Found[" + why + "]";
        }
    }

    private enum Kind { FIXED, NAME, PASSWORD }

    private record Field(String name, String value, Kind kind) {}

    private static final Pattern CAPTCHA_WORDS = Pattern.compile("(?i)captcha|turnstile|friendly-challenge|frc-");
    private static final Pattern LOGIN = Pattern.compile("(?i)log[\\s_-]?in|log[\\s_-]?on|sign[\\s_-]?in");
    private static final Pattern NEW_ACCOUNT = Pattern.compile("(?i)regist|sign[\\s_-]?up|(?:create|new|open)[\\s_-]?(?:an?[\\s_-])?(?:account|user)|subscribe");
    private static final Pattern NAME_WORDS = Pattern.compile("(?i)user|mail|login|account|name");
    private static final String BOXES = "input,select,textarea,button";

    private final URI action;
    private final List<Field> fields;

    private LoginForm(URI action, List<Field> fields) {
        this.action = action;
        this.fields = fields;
    }

    URI action() {
        return action;
    }

    /** What is sent; only in memory. */
    String body(String user, String password) {
        StringBuilder b = new StringBuilder();
        for (Field f : fields) {
            String v = switch (f.kind()) {
                case NAME -> user;
                case PASSWORD -> password;
                case FIXED -> f.value();
            };
            b.append(b.isEmpty() ? "" : "&").append(encode(f.name())).append('=').append(encode(v));
        }
        return b.toString();
    }

    private static String encode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    static Found find(String html, URI page) {
        Document doc = Jsoup.parse(html, page.toString());
        List<Element> best = new ArrayList<>();
        int most = 0;
        for (Element form : doc.select("form")) {
            List<Element> boxes = boxes(doc, form);
            if (!form.attr("method").strip().equalsIgnoreCase("post") || boxes.stream().filter(LoginForm::password).count() != 1) continue;
            int points = points(form, boxes);
            if (points < 0 || points < most) continue;
            if (points > most) best.clear();
            most = points;
            best.add(form);
        }
        if (best.isEmpty()) {
            return new Found(null, "DevBuddy found no login form it can use on " + page.getPath()
                    + ". A login that needs JavaScript, or asks for the password on a second page, doesn't work yet.");
        }
        Element form = best.get(0);
        if (captcha(doc, form)) return new Found(null, CAPTCHA);
        LoginForm chosen = read(doc, form, page);
        if (chosen == null) return new Found(null, "DevBuddy can't read the address of the login form on " + page.getPath() + ".");
        for (Element other : best.subList(1, best.size())) {
            LoginForm o = read(doc, other, page);
            if (o == null || !same(chosen, o)) return new Found(null, "There is more than one login form on " + page.getPath() + ", and DevBuddy can't tell which one is right.");
        }
        return new Found(chosen, null);
    }

    /** The same login shown twice, such as at the top of the page and in the middle. */
    private static boolean same(LoginForm a, LoginForm b) {
        return a.action.getRawAuthority().equals(b.action.getRawAuthority()) && String.valueOf(a.action.getPath()).equals(b.action.getPath())
                && a.name(Kind.NAME).equals(b.name(Kind.NAME)) && a.name(Kind.PASSWORD).equals(b.name(Kind.PASSWORD));
    }

    /** Where it goes and how its two boxes are called: the same form again has the same. */
    String shape() {
        return action.getPath() + " " + name(Kind.NAME) + " " + name(Kind.PASSWORD);
    }

    private String name(Kind kind) {
        return fields.stream().filter(f -> f.kind() == kind).map(Field::name).findFirst().orElse("");
    }

    /** Below 0: this form makes an account, or has no box for a name. */
    private static int points(Element form, List<Element> boxes) {
        if (nameBox(boxes) == null) return -1;
        Element button = button(boxes);
        String says = button == null ? "" : button.attr("name") + " " + button.attr("value") + " " + button.text();
        if (LOGIN.matcher(says).find()) return 2;
        String about = form.id() + " " + form.className() + " " + form.attr("name") + " " + form.attr("action").split("\\?")[0];
        if (NEW_ACCOUNT.matcher(says + " " + about).find()) return -1;
        return LOGIN.matcher(about).find() ? 1 : 0;
    }

    private static List<Element> boxes(Document doc, Element form) {
        List<Element> out = new ArrayList<>();
        for (Element e : doc.select(BOXES)) {
            boolean mine = e.hasAttr("form") ? !form.id().isEmpty() && e.attr("form").equals(form.id()) : e.closest("form") == form;
            if (mine && !e.hasAttr("disabled") && e.closest("fieldset[disabled]") == null) out.add(e);
        }
        return out;
    }

    private static String type(Element e) {
        String t = e.attr("type").strip().toLowerCase(Locale.ROOT);
        return e.normalName().equals("button") ? t.isEmpty() ? "submit" : t : e.normalName().equals("input") ? t.isEmpty() ? "text" : t : "";
    }

    private static boolean password(Element e) {
        return type(e).equals("password");
    }

    /** The box for the email or user name: the one that says so, else the last one before the password. */
    private static Element nameBox(List<Element> boxes) {
        Element before = null;
        Element says = null;
        boolean past = false;
        for (Element e : boxes) {
            if (password(e)) past = true;
            if (!List.of("text", "email", "tel").contains(type(e)) || e.attr("name").isEmpty()) continue;
            if (type(e).equals("email") || e.attr("autocomplete").contains("username")) return e;
            if (!past) before = e;
            if (says == null && e.attr("value").isEmpty() && NAME_WORDS.matcher(e.attr("name") + " " + e.id()).find()) says = e;
        }
        return says != null ? says : before;
    }

    /** The button a person presses: the one that says "log in", else the first. */
    private static Element button(List<Element> boxes) {
        List<Element> all = boxes.stream().filter(e -> type(e).equals("submit")).toList();
        return all.stream().filter(e -> LOGIN.matcher(e.attr("name") + " " + e.attr("value") + " " + e.text()).find()).findFirst().orElse(all.isEmpty() ? null : all.get(0));
    }

    /** In this form, or on the page outside every form, as the invisible ones are. */
    private static boolean captcha(Document doc, Element form) {
        for (Element e : doc.getAllElements()) {
            if (!CAPTCHA_WORDS.matcher(e.className() + " " + e.id() + " " + e.attr("name") + " " + e.attr("src")).find()) continue;
            Element in = e.closest("form");
            if (in == null || in == form) return true;
        }
        return false;
    }

    private static LoginForm read(Document doc, Element form, URI page) {
        List<Element> boxes = boxes(doc, form);
        Element name = nameBox(boxes);
        Element button = button(boxes);
        String to = button != null && button.hasAttr("formaction") ? button.absUrl("formaction") : form.attr("action").isBlank() ? page.toString() : form.absUrl("action");
        URI action;
        try {
            action = URI.create(to.replace(" ", "%20").replaceFirst("#.*$", ""));
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (action.getRawAuthority() == null) return null;
        List<Field> fields = new ArrayList<>();
        for (Element e : boxes) {
            String n = e.attr("name");
            if (n.isEmpty()) continue;
            String type = type(e);
            if (e == name) {
                fields.add(new Field(n, "", Kind.NAME));
            } else if (type.equals("password")) {
                fields.add(new Field(n, "", Kind.PASSWORD));
            } else if (e.normalName().equals("select")) {
                Element o = e.selectFirst("option[selected]") != null ? e.selectFirst("option[selected]") : e.selectFirst("option");
                if (o != null) fields.add(new Field(n, o.hasAttr("value") ? o.attr("value") : o.text(), Kind.FIXED));
            } else if (e.normalName().equals("textarea")) {
                fields.add(new Field(n, e.wholeText(), Kind.FIXED));
            } else if (type.equals("checkbox") || type.equals("radio")) {
                if (e.hasAttr("checked")) fields.add(new Field(n, e.hasAttr("value") ? e.attr("value") : "on", Kind.FIXED));
            } else if (e == button || !List.of("submit", "button", "image", "reset", "file").contains(type)) {
                fields.add(new Field(n, e.attr("value"), Kind.FIXED));
            }
        }
        return fields.stream().noneMatch(f -> f.kind() == Kind.PASSWORD) ? null : new LoginForm(action, List.copyOf(fields));
    }

    @Override
    public String toString() {
        return "LoginForm";
    }
}
