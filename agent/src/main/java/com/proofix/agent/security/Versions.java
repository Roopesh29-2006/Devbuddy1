package com.proofix.agent.security;

import java.util.Arrays;
import java.util.List;

/** Picks the library version to update to. Good enough for advice; the re-scan is what shows the problems are gone. */
final class Versions {
    private Versions() {}

    /**
     * The smallest version that fixes everything fixable: for each problem the nearest fix above {@code installed}, staying on
     * its major version when there is one; then the highest of those. Null when nothing has a fix.
     *
     * @param fixes one entry per problem: its fixed versions separated by commas, or blank
     */
    static String update(String installed, List<String> fixes) {
        String best = null;
        for (String fix : fixes) {
            List<String> above = Arrays.stream(fix.split(",")).map(String::strip)
                    .filter(v -> !v.isEmpty() && compare(v, installed) > 0).sorted(Versions::compare).toList();
            if (above.isEmpty()) continue;
            String pick = above.stream().filter(v -> major(v).equals(major(installed))).findFirst().orElse(above.get(0));
            if (best == null || compare(pick, best) > 0) best = pick;
        }
        // Guava-style flavours: the database names one ("33.7.2-android") while the app uses the other ("-jre")
        return best == null ? null : best.replaceAll("-(android|jre)$", "");
    }

    static String major(String version) {
        return parts(version)[0];
    }

    static int compare(String a, String b) {
        String[] x = parts(a), y = parts(b);
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            String p = i < x.length ? x[i] : "0", q = i < y.length ? y[i] : "0";
            boolean pn = number(p), qn = number(q);
            int c = pn && qn ? Long.compare(Long.parseLong(p), Long.parseLong(q))
                    : pn != qn ? (pn ? 1 : -1) // 2.0.0 is after 2.0.0-rc1
                    : p.compareToIgnoreCase(q);
            if (c != 0) return c;
        }
        return 0;
    }

    private static boolean number(String s) {
        return s.matches("\\d{1,18}");
    }

    private static String[] parts(String version) {
        return version.replaceFirst("^[vV](?=\\d)", "").split("[.+_-]", -1);
    }
}
