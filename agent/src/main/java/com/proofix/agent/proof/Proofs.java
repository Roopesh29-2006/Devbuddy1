package com.proofix.agent.proof;

import com.proofix.agent.tools.ChatRuns;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * The fix proofs of this chat, as {@code prove_fix} results return them (and from the saved chat on
 * {@code --resume}). The report's Proof section and the allowed before/after comparison read them.
 * Only our code's lines are kept; the model never writes them.
 */
public final class Proofs {

    /** One proof that ran to a verdict. */
    public record Done(String page, String what, String result, String headline, List<String> body, List<String> beforeRunIds,
                       List<String> afterRunIds) {
        public Done {
            body = List.copyOf(body);
            beforeRunIds = List.copyOf(beforeRunIds);
            afterRunIds = List.copyOf(afterRunIds);
        }

        /** The Proof section: its heading line, then its lines. */
        public List<String> lines() {
            List<String> out = new ArrayList<>();
            out.add(headline);
            out.addAll(body);
            return out;
        }

        public Set<String> sessions() {
            TreeSet<String> s = new TreeSet<>();
            for (String id : beforeRunIds) s.add(ChatRuns.session(id));
            for (String id : afterRunIds) s.add(ChatRuns.session(id));
            return s;
        }
    }

    private final List<Done> done = new ArrayList<>();

    /** Records a {@code prove_fix} result if it reached a verdict. */
    public synchronized void add(Map<?, ?> result) {
        Done d = parse(result);
        if (d != null) done.add(d);
    }

    static Done parse(Map<?, ?> r) {
        if (!Boolean.TRUE.equals(r.get("ran")) || !(r.get("page") instanceof String page) || !(r.get("what") instanceof String what)
                || !(r.get("result") instanceof String result) || !(r.get("summary") instanceof String headline)
                || !headline.startsWith(ProofVerdict.HEADING) || !(r.get("lines") instanceof List<?> lines)) {
            return null;
        }
        return new Done(page, what, result, headline, strings(lines), strings(r.get("beforeRunIds")), strings(r.get("afterRunIds")));
    }

    private static List<String> strings(Object o) {
        List<String> out = new ArrayList<>();
        if (o instanceof List<?> l) for (Object x : l) if (x instanceof String s) out.add(s);
        return out;
    }

    public synchronized List<Done> all() {
        return List.copyOf(done);
    }

    /** This chat's proofs on {@code page}, oldest first. */
    public synchronized List<Done> forPage(String page) {
        return done.stream().filter(d -> d.page().equals(page)).toList();
    }

    /** True when {@code sessions} are exactly one proof's before and after sessions. */
    public synchronized boolean isPair(Set<String> sessions) {
        for (Done d : done) if (d.sessions().equals(sessions)) return true;
        return false;
    }
}
