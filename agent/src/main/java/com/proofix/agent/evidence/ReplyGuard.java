package com.proofix.agent.evidence;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Checks a free-text reply of the agent (follow-up answers) before it is shown.
 *
 * <p><b>Numbers:</b> every number must be backed by this chat's tool results ({@link Ledger},
 * {@link NumberCheck} tolerances). Ignored: numbers in names, ids, versions, paths, clock times,
 * list numbering, "slowest 5%", and the target. Numbers the person typed are accepted only as bare
 * counts (users, requests, levels), never with %, ms, s or x.
 *
 * <p><b>Untested suggestions</b> (a simple keyword check): a sentence (or clause, split at
 * {@code . ! ? ;} and line breaks) that has a change verb (increase, raise, lower, reduce, add,
 * change, set, switch, enable, disable, batch, cache, rewrite, replace, ...) and a thing to change
 * (pool, setting, config, code, query, call, connection, index, cache, timeout, size, limit, ...) is
 * a suggestion, unless the clause negates it ("don't", "do not", "not", "never", "avoid", "instead
 * of", "won't", "rather than", ...). A reply with a suggestion gets {@value #UNTESTED_NOTE} unless it
 * carries {@value #UNTESTED_LABEL} or {@value #GENERAL_ADVICE}. Its limits: a suggestion worded
 * without these words is missed ("go with fifty connections"), a negation elsewhere in the same
 * clause hides one ("not sure, but raise the pool"), and a statement of fact with a verb and a
 * thing ("the code sets the pool size") gets the note.
 */
public final class ReplyGuard {
    private ReplyGuard() {}

    public static final String WARNING_PREFIX = "Warning: these numbers are not backed by your measurements: ";
    public static final String UNTESTED_NOTE = "Note: this suggestion is untested in your app.";
    public static final String UNTESTED_LABEL = "proposed (untested)";
    public static final String GENERAL_ADVICE = "General advice, not measured in your app:";

    private static final Pattern CHANGE_VERB = Pattern.compile("\\b(increas\\w*|rais\\w*|bump\\w*|lower\\w*|reduc\\w*|decreas\\w*|"
            + "add|adding|change\\w*|set|setting it|switch\\w*|enabl\\w*|disabl\\w*|batch\\w*|cach(e|ing)|rewrit\\w*|replac\\w*|"
            + "tun(e|ing)|resiz\\w*|doubl\\w*|grow\\w*|shrink\\w*|remov\\w*|fix\\w*)\\b");
    private static final Pattern THING = Pattern.compile("\\b(pool\\w*|setting\\w*|config\\w*|code|quer(y|ies)|calls?|"
            + "connections?|index\\w*|cache|timeouts?|size|limits?|threads?|memory)\\b");
    private static final Pattern NEGATION = Pattern.compile("\\b(don't|do not|does not|doesn't|not|never|avoid\\w*|instead of|"
            + "won't|will not|rather than|shouldn't|should not|no need|wouldn't|would not|isn't|is not)\\b");

    /** The numbers of {@code reply} not backed by {@code ledger} (the target counts as backed). */
    public static List<String> unbacked(String reply, Ledger ledger, int targetP95Ms) {
        Ledger l = ledger.copy();
        l.add("targetP95Ms", targetP95Ms);
        return NumberCheck.unbacked(reply, l);
    }

    /** The one correction request sent to the model. */
    public static String correction(List<String> unbacked) {
        return "(DevBuddy check, not the person: your last reply has numbers that are not in this chat's measurements: "
                + String.join(", ", unbacked) + ". Write the reply again using only numbers from the tool results, or leave "
                + "those numbers out. Reply with the corrected text only.)";
    }

    /** True when {@code clause} has a change verb and no negation (for a setting named in it). */
    public static boolean suggestsChange(String clause) {
        String t = clause.replace('\u2019', '\'').toLowerCase(Locale.ROOT);
        return CHANGE_VERB.matcher(t).find() && !NEGATION.matcher(t).find();
    }

    /** True when the reply suggests a change without the untested or general-advice label. */
    public static boolean untestedSuggestion(String reply) {
        if (reply == null) return false;
        if (reply.contains(UNTESTED_LABEL) || reply.contains(GENERAL_ADVICE)) return false;
        String t = reply.replace('\u2019', '\'').toLowerCase(Locale.ROOT);
        for (String clause : t.split("[.!?;]+\\s|[.!?;]+$|\\n+")) {
            if (CHANGE_VERB.matcher(clause).find() && THING.matcher(clause).find() && !NEGATION.matcher(clause).find()) return true;
        }
        return false;
    }
}
