package com.proofix.agent.consistency;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.proofix.agent.consistency.Actions.Check;
import com.proofix.agent.consistency.Checker.Bucket;
import com.proofix.agent.consistency.PairRunner.Result;
import com.proofix.agent.consistency.Rules.Unusable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The last finished check of a project, kept in DevBuddy's own folder, so that the same tests can be done again after a fix: the
 * actions, the rules and the setup as they were, and what came out. Names, counts and checksums only, no data of the app.
 * {@code date}: as ISO text with its zone; {@code seconds}: how long the copy took; {@code postgres}: null for SQLite; {@code alone}: what each action did alone.
 */
record Before(String date, String commit, String start, int runs, long seconds, String actions, String rules, String postgres, List<Test> tests, Map<String, Did> alone) {

    enum Kind {
        WRONG("wrong data"), HALF("only half of it was saved"), ERROR("a server error"), SILENT("the app did not answer"), APART("the two got answers that don't go together"),
        /** The data was right, but a page was not one of the usual ones. */
        LOOK(""),
        FINE(""), UNKNOWN("");

        final String words;

        Kind(String words) {
            this.words = words;
        }
    }

    /** What one test gave. {@code why}: why it is not known, or what a fine result doesn't cover; else null. */
    record Outcome(Kind kind, int wrong, int overlapped, String why) {
        static Outcome of(Result r) {
            int all = r.overlapped();
            if (r.notCovered() != null) return new Outcome(Kind.UNKNOWN, 0, all, r.notCovered());
            if (all == 0) return new Outcome(Kind.UNKNOWN, 0, 0, "no try overlapped");
            if (r.notReliable() != null) return new Outcome(Kind.UNKNOWN, 0, all, r.notReliable());
            if (r.count(Bucket.INCONSISTENT) > 0) return new Outcome(Kind.WRONG, r.count(Bucket.INCONSISTENT), all, null);
            if (r.count(Bucket.HALF_DONE) > 0) return new Outcome(Kind.HALF, r.count(Bucket.HALF_DONE), all, null);
            PairRunner.Answers a = r.answers();
            if (a.errors() > 0) return new Outcome(a.errors() == a.silent() ? Kind.SILENT : Kind.ERROR, a.errors(), all, null);
            if (a.other() > 0) return new Outcome(Kind.APART, a.other(), all, null);
            int refused = all - r.count(Bucket.CONSISTENT);
            if (refused > 0) return new Outcome(Kind.UNKNOWN, 0, all, "the app refused " + refused + " of " + all + " overlapped tries, which says nothing about the data");
            if (a.look() > 0) return new Outcome(Kind.LOOK, a.look(), all, null);
            return new Outcome(Kind.FINE, 0, all, r.notWatched().isEmpty() ? null : "in what was watched");
        }

        boolean problem() {
            return !kind.words.isEmpty();
        }

        boolean known() {
            return kind != Kind.UNKNOWN;
        }

        /** For the person. */
        String words() {
            return switch (kind) {
                case UNKNOWN -> "Not known: " + why + ".";
                case FINE -> "No problem found in " + (why == null ? "" : "what was watched, in ") + overlapped + " tries.";
                case LOOK -> "No wrong data in " + overlapped + " tries, but a page that is not a usual one in " + wrong + " of them.";
                default -> "Problem: " + kind.words + " in " + wrong + " of " + overlapped + " tries.";
            };
        }
    }

    /**
     * {@code ms}: for all {@code done} tries. {@code anyway}: rules that are broken without any overlap. {@code inOrder}: a checksum of what
     * is saved when the two are done one after the other; null when that is not the same each time.
     */
    record Test(String name, String first, String second, boolean same, Outcome outcome, int done, long ms, List<String> anyway, String inOrder) {
        static Test of(Check k, Result r, long ms, String inOrder) {
            return new Test(k.name(), k.pair().a().name(), k.pair().b().name(), k.same(), Outcome.of(r), r.done(), ms, List.copyOf(r.brokenAnyway()), inOrder);
        }
    }

    /** What an action did alone. {@code rows}: tables it changed, with how many rows more each had; {@code broke}: rules that were broken after it. */
    record Did(Map<String, Long> rows, List<String> broke) {}

    private static final ObjectMapper JSON = new ObjectMapper();

    private static Path file(Path home, Path repo) throws IOException {
        return Remembered.folder(home, repo).resolve("last.json");
    }

    /** Refuses when there is none, or when it is not as DevBuddy saved it. */
    static Before read(Path home, Path repo) throws Unusable, IOException {
        Before b = saved(home, repo);
        if (b == null) throw new Unusable("there is no finished check of this folder to compare with. Checks made with an older DevBuddy didn't save enough. Run \"check my app\" first");
        return b;
    }

    private static Before saved(Path home, Path repo) throws Unusable, IOException {
        Path file = file(home, repo);
        if (!Files.isRegularFile(file)) return null;
        try {
            JsonNode all = JSON.readTree(Files.readString(file, StandardCharsets.UTF_8));
            String check = all.path("check").asText("");
            if (!PostgresReset.sha(check).equals(all.path("checksum").asText(""))) throw new Unusable("the saved check was changed after DevBuddy wrote it, so it can't be compared with. Run \"check my app\" again");
            return JSON.readValue(check, Before.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new Unusable("the saved check can't be read. Run \"check my app\" again");
        }
    }

    /** The next tests of the same check, with the same commit, actions, rules and setup, are joined to it: none of its stories is lost. */
    void save(Path home, Path repo) throws IOException {
        if (tests.stream().noneMatch(t -> t.outcome().known())) return; // nothing to compare with later
        Before all = this;
        try {
            Before old = saved(home, repo);
            if (old != null && old.sameSetup(this)) all = joined(old);
        } catch (Unusable e) {
            // the old one is no use any more
        }
        Path file = file(home, repo);
        Files.createDirectories(file.getParent());
        ObjectNode out = JSON.createObjectNode();
        String check = JSON.writeValueAsString(all);
        out.put("checksum", PostgresReset.sha(check)).put("check", check);
        Path part = file.resolveSibling("last.part");
        Files.writeString(part, JSON.writeValueAsString(out), StandardCharsets.UTF_8);
        Files.move(part, file, StandardCopyOption.REPLACE_EXISTING);
    }

    private boolean sameSetup(Before o) throws Unusable {
        Actions a = Actions.parse(actions);
        Actions b = Actions.parse(o.actions);
        return commit.equals(o.commit) && start.equals(o.start) && rules.equals(o.rules) && java.util.Objects.equals(postgres, o.postgres)
                && a.all().equals(b.all()) && java.util.Objects.equals(a.nextPage(), b.nextPage());
    }

    private Before joined(Before old) {
        Map<String, Test> both = new LinkedHashMap<>();
        for (Test t : old.tests) both.put(t.name(), t);
        for (Test t : tests) both.put(t.name(), t);
        Map<String, Did> did = new TreeMap<>(old.alone);
        did.putAll(alone);
        return new Before(date, commit, start, Math.max(runs, old.runs), Math.max(seconds, old.seconds), actions, rules, postgres, new ArrayList<>(both.values()), did);
    }

    String shortCommit() {
        return commit.substring(0, Math.min(7, commit.length()));
    }

    /** The tests, with the actions of the same file. */
    List<Check> checks(Actions of) throws Unusable {
        List<Check> out = new ArrayList<>();
        for (Test t : tests) out.add(new Check(new Actions.Pair(action(of, t.first()), action(of, t.second())), t.same(), null));
        return out;
    }

    private static Actions.Action action(Actions of, String name) throws Unusable {
        return of.all().stream().filter(a -> a.name().equals(name)).findFirst().orElseThrow(() -> new Unusable("the saved check names an action that it doesn't have"));
    }
}
