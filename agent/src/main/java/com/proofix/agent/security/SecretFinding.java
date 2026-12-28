package com.proofix.agent.security;

import java.util.List;

/**
 * What looks like a secret of one kind ({@code rule}) in one file: the {@code lines} it is on in the files now, and the
 * {@code commits} of the git history that added one. Never the secret itself. A finding is a pattern match, not proof:
 * nothing checks whether the secret still works. HIGH: in the git history, so everyone with the repository has it.
 * MEDIUM: only in the files on this machine.
 */
public record SecretFinding(Severity severity, String rule, String description, String file, List<Integer> lines,
                            List<String> commits) {

    public SecretFinding {
        lines = List.copyOf(lines);
        commits = List.copyOf(commits);
    }

    static SecretFinding of(String rule, String description, String file, List<Integer> lines, List<String> commits) {
        return new SecretFinding(commits.isEmpty() ? Severity.MEDIUM : Severity.HIGH, rule, description, file, lines, commits);
    }
}
