package com.proofix.agent.experiment;

import com.proofix.agent.tools.ChatRuns;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The setting experiments of this chat, as {@code run_experiment} results return (and from the
 * saved chat on {@code --resume}). The report's Experiment section, the validator's rules about
 * settings and the one allowed cross-session comparison (baseline vs experiment) read them.
 */
public final class Experiments {

    /** One experiment that ran: the setting, its value and the value before, the classification and summary, the two sessions' runs. */
    public record Done(String page, String setting, int value, int current, Comparison.Kind kind, String summary,
                       List<String> baselineRunIds, List<String> experimentRunIds) {
        public Done {
            baselineRunIds = List.copyOf(baselineRunIds);
            experimentRunIds = List.copyOf(experimentRunIds);
        }

        public Set<String> sessions() {
            java.util.TreeSet<String> s = new java.util.TreeSet<>();
            for (String id : baselineRunIds) s.add(ChatRuns.session(id));
            for (String id : experimentRunIds) s.add(ChatRuns.session(id));
            return s;
        }
    }

    private final List<Done> done = new ArrayList<>();

    /** Records a {@code run_experiment} result if it ran and was classified. */
    public synchronized void add(Map<?, ?> result) {
        Done d = parse(result);
        if (d != null) done.add(d);
    }

    static Done parse(Map<?, ?> r) {
        if (!Boolean.TRUE.equals(r.get("ran")) || !(r.get("page") instanceof String page) || !(r.get("setting") instanceof String setting)
                || !(r.get("value") instanceof Number value) || !(r.get("current") instanceof Number current)
                || !(r.get("classification") instanceof String kind) || !(r.get("summary") instanceof String summary)) {
            return null;
        }
        try {
            return new Done(page, setting, value.intValue(), current.intValue(), Comparison.Kind.valueOf(kind), summary,
                    strings(r.get("baselineRunIds")), strings(r.get("experimentRunIds")));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static List<String> strings(Object o) {
        List<String> out = new ArrayList<>();
        if (o instanceof List<?> l) for (Object x : l) if (x instanceof String s) out.add(s);
        return out;
    }

    public synchronized List<Done> all() {
        return List.copyOf(done);
    }

    /** This chat's experiments on {@code page}, oldest first. */
    public synchronized List<Done> forPage(String page) {
        return done.stream().filter(d -> d.page().equals(page)).toList();
    }

    /** The latest experiment on {@code setting} (any page), or null. */
    public synchronized Done latest(String setting) {
        for (int i = done.size() - 1; i >= 0; i--) if (done.get(i).setting().equals(setting)) return done.get(i);
        return null;
    }

    /** True when {@code sessions} are exactly one experiment's baseline and experiment sessions. */
    public synchronized boolean isPair(Set<String> sessions) {
        for (Done d : done) if (d.sessions().equals(sessions)) return true;
        return false;
    }
}
