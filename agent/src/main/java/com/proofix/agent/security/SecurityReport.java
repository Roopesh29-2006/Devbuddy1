package com.proofix.agent.security;

import java.io.PrintStream;
import java.util.List;

/** Prints what the checks found, in plain words. {@code all}: also the MEDIUM and LOW library and configuration problems. */
final class SecurityReport {
    private SecurityReport() {}

    static final int MAX_COMMITS_SHOWN = 3;
    static final String BIG_FILES = "Files over " + Gitleaks.MAX_FILE_MB + " MB were not read.";

    static void secrets(List<SecretFinding> found, boolean history, PrintStream out) {
        out.println();
        out.println("== Secrets ==");
        if (found.isEmpty()) {
            out.println("No secrets found in " + (history ? "the files or the git history" : "the files (no git history to check)")
                    + ". This finds known secret patterns; it cannot prove there are none.");
            out.println(BIG_FILES);
            return;
        }
        out.println(BIG_FILES);
        long high = found.stream().filter(f -> f.severity() == Severity.HIGH).count();
        out.println("Possible secrets: " + found.size() + " (" + high + " HIGH, " + (found.size() - high) + " MEDIUM)");
        for (SecretFinding f : found) {
            out.println();
            out.println(f.severity() + "  " + f.file() + "  [" + f.rule() + "]");
            if (!f.description().isEmpty()) out.println("  " + f.description());
            if (f.lines().isEmpty()) out.println("  Not in the files now, but still in the git history.");
            else out.println("  In the file now: line " + String.join(", ", f.lines().stream().map(String::valueOf).toList()));
            if (!f.commits().isEmpty()) {
                int shown = Math.min(MAX_COMMITS_SHOWN, f.commits().size());
                out.println("  Commits: " + String.join(", ", f.commits().subList(0, shown).stream().map(c -> c.substring(0, 10)).toList())
                        + (f.commits().size() > shown ? " and " + (f.commits().size() - shown) + " more" : ""));
            }
        }
        out.println();
        out.println("These are suspected, not confirmed: check each one. The secret values are not shown.");
        if (high > 0) {
            out.println("HIGH: if it is real, replace it at its provider first; removing it from the code leaves it in the git history.");
        }
        if (high < found.size()) {
            out.println("MEDIUM: not in the git history; keep it out of commits (an environment variable, or a file git ignores).");
        }
    }

    static void trivy(Trivy.Result r, boolean all, PrintStream out) {
        out.println();
        out.println("== Libraries with known problems ==");
        if (r.findings().isEmpty()) {
            out.println(r.libraries() == 0 ? "No libraries were found to check." : "None of the " + r.libraries() + " libraries checked has a known problem.");
        } else {
            out.println(r.findings().size() + " of the app's libraries need attention (" + r.libraries() + " checked).");
        }
        int hidden = 0;
        for (LibraryFinding f : r.findings()) {
            if (!all && !f.severity().urgent()) {
                hidden++;
                continue;
            }
            LibraryFinding.Issue worst = f.issues().get(0);
            out.println();
            out.println(f.severity() + "  " + f.library() + " " + f.version() + "  (" + f.file() + ")");
            out.println("  " + (f.issues().size() == 1 ? "Known problem: " : f.issues().size() + " known problems, the worst: ") + worst.title()
                    + " [" + worst.id() + "]");
            if (f.update() == null) {
                out.println("  No fixed version yet. Check whether the app needs this library.");
            } else {
                out.println("  Fix: update to " + f.update() + " or newer." + (f.majorUpdate() ? " This is a new major version: test the app well." : "")
                        + (f.withoutFix() > 0 ? " " + f.withoutFix() + " of the problems have no fix yet." : ""));
            }
            if (!worst.url().isEmpty()) out.println("  More: " + worst.url());
        }
        hidden(hidden, "libraries with MEDIUM or LOW problems", out);

        if (!r.configs().isEmpty()) {
            out.println();
            out.println("== Risky configuration ==");
            hidden = 0;
            for (Trivy.ConfigFinding c : r.configs()) {
                if (!all && !c.severity().urgent()) {
                    hidden++;
                    continue;
                }
                out.println();
                out.println(c.severity() + "  " + c.file() + (c.line() > 0 ? " line " + c.line() : "") + "  [" + c.id() + "]");
                out.println("  " + c.title());
                if (!c.fix().isEmpty()) out.println("  Fix: " + c.fix());
            }
            hidden(hidden, "MEDIUM or LOW settings", out);
        }

        if (!r.gaps().isEmpty()) {
            out.println();
            out.println("== Not fully checked ==");
            out.println("DevBuddy could not see all libraries of these files, so they may have problems that are not listed above:");
            for (Coverage.Gap g : r.gaps()) {
                out.println("  " + g.file() + ": " + g.why() + ".");
                out.println("    To do: " + g.todo() + ".");
            }
        }
    }

    private static void hidden(int n, String what, PrintStream out) {
        if (n == 0) return;
        out.println();
        out.println("Not shown: " + n + " " + what + ". Add --all to see them.");
    }
}
