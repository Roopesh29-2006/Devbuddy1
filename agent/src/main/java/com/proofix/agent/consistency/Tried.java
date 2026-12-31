package com.proofix.agent.consistency;

import com.proofix.agent.consistency.Actions.Action;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** What came out of trying every action once, alone. Only names and status codes. */
final class Tried {
    private Tried() {}

    /** One action. {@code failed}: why it didn't work, or null. {@code writes}: tables. {@code broke}: rules that are broken after it, and were not before. */
    record Alone(Action action, int status, String failed, Set<String> writes, List<String> broke) {
        boolean worked() {
            return failed == null;
        }
    }

    /** {@code left}: corrections that are left, by action. {@code normal}: "rule" with "action", which the person called normal. */
    static String text(List<Alone> all, Map<String, Integer> left, List<String> normal) {
        StringBuilder s = new StringBuilder("Every action alone:\n");
        for (Alone a : all) {
            s.append("    ").append(a.action().name()).append(": ");
            if (a.worked()) {
                s.append("answered with status ").append(a.status()).append(", changes ").append(names(a.writes())).append('\n');
            } else {
                int n = left.getOrDefault(a.action().name(), 0);
                s.append(n > 0 ? "failed: " : "COULDN'T RUN: ").append(a.failed()).append(n > 0 ? "; " + n + (n == 1 ? " correction is" : " corrections are") + " left" : "; no corrections are left").append('\n');
            }
        }
        for (Alone a : all) for (String r : a.broke()) {
            s.append("The rule \"").append(r).append("\" is broken after \"").append(a.action().name()).append("\" alone, without any overlap: ")
                    .append(normal.contains("\"" + r + "\" with \"" + a.action().name() + "\"") ? "HIDDEN from the problems, because you said this is normal" : "an ordinary bug, or a wrong rule").append(".\n");
        }
        return s.toString();
    }

    private static String names(Set<String> tables) {
        return tables.isEmpty() ? "no table" : String.join(", ", tables);
    }
}
