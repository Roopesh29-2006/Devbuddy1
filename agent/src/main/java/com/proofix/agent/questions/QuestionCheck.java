package com.proofix.agent.questions;

import com.fasterxml.jackson.databind.JsonNode;
import com.proofix.agent.evidence.Ledger;
import com.proofix.agent.evidence.NumberCheck;
import com.proofix.agent.evidence.ReplyGuard;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Whether an answer of the AI may be shown. Code decides, from the page's own facts: the fact must exist, every number must
 * be measured or marked as one to try, and nothing may be said to have broken or held, because nothing was tested.
 */
final class QuestionCheck {
    private QuestionCheck() {}

    static final List<String> SIDES = List.of("input", "database", "other services", "other users", "order of steps");
    static final int LONGEST = 400;

    /** Exactly one of the two is set. */
    record Judged(Question question, Question.Rejected rejected) {}

    /** The numbers of a text that nobody measured and that the AI wants to try, or why the text may not be shown. */
    private record Text(List<Question.Try> toTry, String why) {}

    private static final Pattern RESULT = Pattern.compile("(?i)\\b(?:broke|broken|breaks|crash(?:es|ed)?|held|holds|collapsed|safe|safely|secure)\\b");
    private static final Pattern RESULT_ASKED = Pattern.compile("(?i)\\b(?:broke|crashed|held|collapsed)\\b");
    private static final Pattern FAILED = Pattern.compile("(?i)\\bfail(?:s|ed|ing|ures?)?\\b");
    private static final Pattern SPEED = Pattern.compile("(?i)\\b(?:slow\\w*|fast\\w*|quick\\w*)\\b");
    /** "hundreds of" and "clicks twice" are ways to speak; these are numbers that the check of numbers can't see. */
    private static final Pattern WORDS = Pattern.compile("(?i)\\b(?:three|four|five|six|seven|eight|nine|ten|eleven|twelve|(?:thir|four|fif|six|seven|eigh|nine)teen|twenty|thirty|"
            + "forty|fifty|sixty|seventy|eighty|ninety|dozen|hundred|thousand|million)\\b|\\b(?:twice|double|triple)\\s+(?:as|the)\\b");
    private static final Pattern PARTS = Pattern.compile("(?i)[,;:?!]|\\.(?=\\s|$)|\\b(?:and|but|because|since|while|when|if|although)\\b");
    private static final Pattern CALCULATES = Pattern.compile("(?i)\\b(?:calculat\\w*|comput\\w*|processor)\\b");
    private static final Pattern WAITS = Pattern.compile("(?i)\\bwait\\w*\\b");
    private static final Pattern DATABASE = Pattern.compile("(?i)\\b(?:database|quer(?:y|ies))\\b");
    private static final Pattern OTHER = Pattern.compile("(?i)\\b(?:other|else)\\b");
    private static final Pattern SEVERAL = Pattern.compile("(?i)\\b(?!1\\b)\\d+\\s+(?:users|people|persons|visitors)\\b");
    private static final Pattern WITH_CALLS = Pattern.compile("(?i)\\bwith\\s+(?:only\\s+|just\\s+)?\\d+\\s+database\\s+calls?\\b");
    private static final Pattern PAGE_TIME = Pattern.compile("(?i)\\b(?:time|page|takes?|took)\\b");
    private static final Pattern NOT_PAGE_TIME = Pattern.compile("(?i)\\b(?:database|quer(?:y|ies)|calls?|calculat\\w*|comput\\w*|processor|wait\\w*|spen[dt]s?|goes?|used?)\\b");
    /** After "50 times": a comparison, which needs two times of the page. */
    private static final Pattern COMPARED = Pattern.compile("(?i)^\\s+(?:as|the|more|less|\\w+er)\\b");
    private static final Pattern PEOPLE = Pattern.compile("(?i)^\\s+(?:(?!per\\b)[a-z]+\\s+)?(?:users?|people|persons?|visitors?|requests?|tabs?|clicks?)\\b");
    /** What Quick Check can send more of. */
    private static final Pattern USERS = Pattern.compile("(?i)\\b(?:users?|people|persons?|visitors?)$");
    private static final Pattern REQUESTS = Pattern.compile("(?i)\\brequests?$");
    private static final Pattern CONNECTIONS = Pattern.compile("(?i)^\\s+(?:[a-z]+\\s+){0,2}connections?\\b");
    /** What a number to try counts: "100 order lines", "500 records". */
    private static final Pattern THINGS = Pattern.compile("(?i)^\\s+(?:(?!(?:in|on|at|of|to|for|from|with|per|and|or|is|are|the|a|an|as|by|then|than)\\b)[a-z]+\\s+){0,2}?[a-z]{2,}s\\b(?<!\\b(?:is|as|has|was))");

    static Judged question(JsonNode q, String id, FactSheet page, boolean namesOnly) {
        String side = q.path("side").asText("").strip().toLowerCase(Locale.ROOT);
        String asked = plain(q.path("question").asText(""));
        String who = plain(q.path("who").asText(""));
        String factId = q.path("fact").asText("").strip();
        Fact fact = page.fact(factId);
        String why = null;
        if (!SIDES.contains(side)) why = "it names none of the five sides";
        else if (asked.isEmpty() || !asked.endsWith("?")) why = "it is not a question";
        else if (asked.length() > LONGEST || who.length() > LONGEST) why = "it is too long";
        else if (who.isEmpty()) why = "it doesn't say who gets hurt";
        else if (!namesOnly) why = noFact(factId, fact, page);
        Set<Double> toTry = new HashSet<>();
        for (JsonNode n : q.path("try")) if (n.isNumber()) toTry.add(n.asDouble());
        Ledger ledger = page.ledger();
        Text text = why != null ? null : numbers(asked, ledger, toTry);
        if (text != null) why = text.why();
        Text hurt = why != null ? null : numbers(who, ledger, toTry);
        if (hurt != null) why = hurt.why();
        if (why == null) why = otherTime(asked, fact, page, toTry);
        if (why == null) why = otherTime(who, fact, page, toTry);
        if (why == null) why = claims(asked, fact);
        if (why == null && RESULT.matcher(who).find()) why = "it says that something broke, held or is safe, and nothing was tested";
        if (why != null) return new Judged(null, new Question.Rejected(page.page(), side, asked, factId, why));
        List<Question.Try> tries = java.util.stream.Stream.concat(text.toTry().stream(), hurt.toTry().stream()).distinct().toList();
        return new Judged(new Question(id, page, side, asked, who, fact, Question.Move.of(q.path("move").asText("")), tries), null);
    }

    /** Null when {@code why} may be shown as the reason for {@code factId}, else what is wrong with it. */
    static String reason(String why, String factId, FactSheet page) {
        String no = noFact(factId, page.fact(factId), page);
        if (no != null) return no;
        if (why.isEmpty() || why.length() > LONGEST) return why.isEmpty() ? "it gives no reason" : "it is too long";
        Text t = numbers(why, page.ledger(), Set.of());
        if (t.why() != null) return t.why();
        String other = otherTime(why, page.fact(factId), page, Set.of());
        if (other != null) return other;
        if (ReplyGuard.untestedSuggestion(why)) return "it suggests a change, and nothing was tested";
        return claims(why, page.fact(factId));
    }

    private static String noFact(String id, Fact fact, FactSheet page) {
        if (id.isEmpty()) return "it names no fact";
        if (fact == null) return id.startsWith(page.id() + ".") || !id.matches("P\\d+\\.F\\d+") ? "its fact " + short_(id) + " doesn't exist" : "its fact " + short_(id) + " belongs to another page";
        return fact.measured() ? null : "its fact " + id + " was not measured";
    }

    private static String short_(String id) {
        return id.length() > 20 ? id.substring(0, 20) + "..." : id;
    }

    /** Every number is one of the page's facts, or one to try that is listed on its own; a measured one is never listed. */
    private static Text numbers(String text, Ledger ledger, Set<Double> toTry) {
        Matcher w = WORDS.matcher(text);
        if (w.find()) return new Text(null, "it writes a number as a word (" + w.group() + "), so code can't check it");
        List<String> unknown = new ArrayList<>();
        List<Question.Try> tries = new ArrayList<>();
        for (NumberCheck.Found f : NumberCheck.find(text)) {
            if (counted(f, text, ledger)) continue;
            boolean marked = toTry.contains(f.written().value());
            if (!marked) {
                if (people(f, text) || !NumberCheck.backed(f.written(), ledger)) unknown.add(f.written().text());
                continue;
            }
            if (!measured(f, text, ledger)) tries.add(toTry(f, text));
        }
        if (!unknown.isEmpty()) return new Text(null, "its number " + String.join(", ", unknown) + " was not measured and is not marked as one to try");
        return new Text(tries, null);
    }

    private static Question.Try toTry(NumberCheck.Found f, String text) {
        String rest = text.substring(f.end());
        for (Pattern p : List.of(PEOPLE, CONNECTIONS, THINGS)) {
            Matcher m = p.matcher(rest);
            if (f.written().unit() != NumberCheck.Unit.NONE || !m.find()) continue;
            return new Question.Try(f.written().text() + m.group(), p == PEOPLE && USERS.matcher(m.group()).find() ? Question.Move.MORE_USERS : p == CONNECTIONS ? Question.Move.FEWER_CONNECTIONS : Question.Move.NONE);
        }
        return new Question.Try(f.written().text(), Question.Move.NONE);
    }

    /** Measured, although the AI lists it as one to try. A number without a unit must be exactly the one of the same thing. */
    private static boolean measured(NumberCheck.Found f, String text, Ledger ledger) {
        if (people(f, text)) return false; // counted() knows how many were there
        NumberCheck.Unit unit = f.written().unit();
        if (unit != NumberCheck.Unit.NONE) return unit != NumberCheck.Unit.RATIO && NumberCheck.backed(f.written(), ledger);
        String next = text.substring(f.end()).strip().toLowerCase(Locale.ROOT);
        return ledger.values().stream().anyMatch(v -> v.value() == f.written().value() && (v.key().equals("bytes") || v.key().equals("processes")) && next.startsWith(v.key().substring(0, 4)));
    }

    /**
     * A measured time must be said about what it was measured for: the slowest time of the page is not "ms in the
     * database". Without such a word it must be the time of the page or of the question's own fact.
     */
    private static String otherTime(String text, Fact own, FactSheet page, Set<Double> toTry) {
        for (NumberCheck.Found f : NumberCheck.find(text)) {
            NumberCheck.Unit unit = f.written().unit();
            if (unit != NumberCheck.Unit.MS && unit != NumberCheck.Unit.SECONDS && unit != NumberCheck.Unit.PERCENT) continue;
            if (toTry.contains(f.written().value()) && !NumberCheck.backed(f.written(), page.ledger())) continue;
            String part = part(text, f.start(), f.end());
            if (unit == NumberCheck.Unit.PERCENT) {
                if (!rightShare(f.written(), part, page)) return "its number " + f.written().text() + " was measured for something else on this page";
                continue;
            }
            Predicate<Fact> fits = pageTimeWithCalls(f, part) ? x -> x.kind() == Fact.Kind.TIME
                    : CALCULATES.matcher(part).find() ? x -> x.kind() == Fact.Kind.CALCULATING
                    : WAITS.matcher(part).find() ? x -> x.kind() == Fact.Kind.WAITING || x.kind() == Fact.Kind.OTHER_TIME || x.kind() == Fact.Kind.TIME
                    : DATABASE.matcher(part).find() ? x -> x.kind() == Fact.Kind.DB_TIME || x.kind() == Fact.Kind.WAITING
                    : x -> x.kind() == Fact.Kind.TIME || x.equals(own);
            boolean right = page.facts().stream().filter(fits).anyMatch(x -> {
                Ledger one = new Ledger();
                x.into(one);
                return NumberCheck.backed(f.written(), one);
            });
            if (!right) return "its number " + f.written().text() + " was measured for something else on this page";
        }
        return null;
    }

    /** A share was measured with 1 user, and belongs to the one thing its part of the sentence names. */
    private static boolean rightShare(NumberCheck.Written w, String part, FactSheet page) {
        List<String> named = new ArrayList<>();
        if (CALCULATES.matcher(part).find()) named.add("calculatingShare");
        if (WAITS.matcher(part).find()) named.add("waitingShare");
        else if (DATABASE.matcher(part).find()) named.add("databaseShare"); // "waiting for a database connection" is waiting
        if (OTHER.matcher(part).find()) named.add("otherShare");
        if (named.size() != 1 || SEVERAL.matcher(part).find()) return false;
        Ledger one = new Ledger();
        page.ledger().values().stream().filter(v -> v.key().equals(named.get(0))).forEach(v -> one.add(v.key(), v.value()));
        return NumberCheck.backed(w, one);
    }

    /**
     * "The time with 1 user is 7.1 ms with only 1 database call": a time of the page, and beside it how many calls it makes.
     * Only in this order, and only when nothing else in the sentence part speaks of the database or of its calls.
     */
    private static boolean pageTimeWithCalls(NumberCheck.Found f, String part) {
        int at = part.indexOf(f.written().text());
        Matcher calls = WITH_CALLS.matcher(part);
        if (at < 0 || !calls.find(at + f.written().text().length())) return false;
        String rest = part.substring(0, calls.start()) + " " + part.substring(calls.end());
        return PAGE_TIME.matcher(part.substring(0, at)).find() && !NOT_PAGE_TIME.matcher(rest).find();
    }

    /** The part of the sentence around a number: "10 users come" and "200 ms go to the database" are two. */
    private static String part(String text, int start, int end) {
        int from = 0;
        Matcher m = PARTS.matcher(text);
        while (m.find()) {
            if (m.start() >= end) return text.substring(from, m.start());
            if (m.end() <= start) from = m.end();
        }
        return text.substring(from);
    }

    /** "52 calls", "10 users" and "50 times" as counted on this page: measured, also when the AI lists it as one to try. */
    private static boolean counted(NumberCheck.Found f, String text, Ledger ledger) {
        NumberCheck.Written w = f.written();
        Matcher of = PEOPLE.matcher(text.substring(f.end()));
        if (of.find()) {
            String key = REQUESTS.matcher(of.group()).find() ? "requests" : "users";
            return ledger.values().stream().anyMatch(v -> v.value() == w.value() && v.key().equals(key));
        }
        if (w.unit() == NumberCheck.Unit.MS) return ledger.values().stream().anyMatch(v -> v.value() == w.value() && v.kind() == Ledger.Kind.MS);
        boolean times = w.unit() == NumberCheck.Unit.RATIO && w.text().toLowerCase(Locale.ROOT).endsWith("times") && !COMPARED.matcher(text.substring(f.end())).find();
        if (w.unit() != NumberCheck.Unit.NONE && !times) return false;
        return ledger.values().stream().anyMatch(v -> v.value() == w.value() && v.key().equals("count"));
    }

    /** A number of users is only measured when so many opened the page: 50 repeated calls don't make "50 users" a fact. */
    private static boolean people(NumberCheck.Found f, String text) {
        return PEOPLE.matcher(text.substring(f.end())).find();
    }

    /** What a sentence says as true needs a fact; a question may ask about anything, but not as if it had happened. */
    private static String claims(String text, Fact fact) {
        for (String sentence : text.split("(?<=[.!?])\\s+")) {
            boolean asks = sentence.endsWith("?");
            if ((asks ? RESULT_ASKED : RESULT).matcher(sentence).find()) return "it says that something broke, held or is safe, and nothing was tested";
            if (asks) continue;
            if (FAILED.matcher(sentence).find() && (fact == null || fact.kind() != Fact.Kind.ERRORS)) return "it says that something failed, and its fact doesn't";
            if (SPEED.matcher(sentence).find() && (fact == null || !fact.kind().time())) return "it says slow or fast, and its fact is not a time";
        }
        return null;
    }

    /** One line without control characters. */
    static String plain(String s) {
        return s.replaceAll("[\\p{Cntrl}\\p{Cf}]+", " ").replaceAll("\\s+", " ").strip();
    }
}
