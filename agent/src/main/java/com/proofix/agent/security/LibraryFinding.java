package com.proofix.agent.security;

import java.util.Comparator;
import java.util.List;

/**
 * One library version with known problems, as one dependency file brings it in. {@code update}: the version that fixes every
 * problem that has a fix, or null when none has. {@code issues}: the worst first.
 */
public record LibraryFinding(String file, String library, String version, String update, List<Issue> issues) {

    /** One known problem. {@code fixed}: the versions that fix it as the database lists them ("2.1.4, 3.0.1"), or "". */
    public record Issue(String id, Severity severity, String title, String url, String fixed) {}

    static LibraryFinding of(String file, String library, String version, List<Issue> issues) {
        List<Issue> worstFirst = issues.stream().sorted(Comparator.comparing(Issue::severity).thenComparing(Issue::id)).toList();
        return new LibraryFinding(file, library, version, Versions.update(version, issues.stream().map(Issue::fixed).toList()), worstFirst);
    }

    public Severity severity() {
        return issues.get(0).severity();
    }

    public long withoutFix() {
        return issues.stream().filter(i -> i.fixed().isBlank()).count();
    }

    /** The update crosses a major version, so the app's code may need changes. */
    public boolean majorUpdate() {
        return update != null && !Versions.major(update).equals(Versions.major(version));
    }
}
