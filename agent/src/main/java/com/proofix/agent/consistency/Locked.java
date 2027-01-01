package com.proofix.agent.consistency;

import com.proofix.agent.consistency.Actions.Check;
import com.proofix.agent.consistency.Actions.Pair;
import com.proofix.agent.consistency.Rules.Unusable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * What one yes covers: the start command and the files exactly as they were read. Everything is parsed from the same texts the
 * checksum is made of, so a file that changes later changes nothing here.
 */
record Locked(Actions actions, Rules rules, PostgresSetup postgres, String start, int runs, String checksum, Texts texts) {

    /** As they were read; {@code postgres} may be null. */
    record Texts(String actions, String rules, String postgres) {}

    /** {@code postgres} may be null. */
    static Locked read(Path actions, Path rules, Path postgres, String start, int runs) throws Unusable {
        String a = text(actions, "the actions file");
        String r = text(rules, "the rules file");
        String p = postgres == null ? null : text(postgres, "the PostgreSQL file");
        StringBuilder all = new StringBuilder("check 1\n").append(runs).append('\n');
        for (String part : new String[] {start, a, r, p}) all.append(part == null ? "-" : part.length() + ":" + part).append('\n');
        return new Locked(Actions.parse(a), Rules.parse(r), p == null ? null : PostgresSetup.parse(p), start, runs, PostgresReset.sha(all.toString()), new Texts(a, r, p));
    }

    private static String text(Path file, String what) throws Unusable {
        try {
            return Files.readString(file, StandardCharsets.UTF_8).replace("\r\n", "\n");
        } catch (IOException e) {
            throw new Unusable(what + " can't be read");
        }
    }

    /** Refuses when this is not what the person said yes to. */
    void is(String agreed) throws Unusable {
        if (!checksum.equals(agreed)) throw new Unusable("the tests, the rules or the setup changed after the yes, so nothing was run. Ask again");
    }

    /** What the person is shown: names, addresses and counts only. */
    List<String> shown() {
        List<String> out = new ArrayList<>();
        for (Pair p : actions.pairs()) {
            List<Check> checks = actions.checks(p);
            for (Check k : checks) out.add("Test: " + k.name() + ", up to " + runs + " runs");
            if (checks.isEmpty()) out.add("Test only if both change the same data: " + p.name());
        }
        for (Check k : actions.normal()) out.add("Not run, because you call it normal: " + k.name());
        for (String r : rules.names()) out.add("Rule: " + r);
        for (String i : rules.ignored()) out.add("Not compared, by the rules file: " + i);
        if (actions.nextPage() != null) out.add("Page opened after every try: " + actions.nextPage());
        if (postgres != null) for (String c : postgres.commands()) out.add("Command run in the copy: " + c);
        if (postgres != null) out.add("Variables set for the copy: " + String.join(", ", new java.util.TreeSet<>(postgres.env().keySet())));
        out.add("Start command: " + (start.isBlank() ? "the one DevBuddy finds" : start));
        return out;
    }
}
