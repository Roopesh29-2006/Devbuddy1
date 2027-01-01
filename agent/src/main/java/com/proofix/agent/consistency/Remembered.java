package com.proofix.agent.consistency;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * What DevBuddy keeps about one project between two starts, in its own folder: how often an action was corrected, and what the
 * person called normal. Names and checksums only.
 */
final class Remembered {

    /** Tries after the first one. */
    static final int CORRECTIONS = 3;

    /** {@code rule}: null when a whole test is normal. {@code what}: an action, or a test. {@code definition}: the checksum of both as they were then. */
    record Normal(String rule, String what, String definition) {
        String words() {
            return rule == null ? what : "\"" + rule + "\" with \"" + what + "\"";
        }
    }

    private final Path file;
    private final ObjectNode all;

    private Remembered(Path file, ObjectNode all) {
        this.file = file;
        this.all = all;
    }

    /** {@code home}: DevBuddy's own folder; {@code repo}: the person's project, which is only named by a checksum. */
    static Remembered of(Path home, Path repo) throws IOException {
        Path file = folder(home, repo).resolve("remembered.json");
        ObjectNode all = new ObjectMapper().createObjectNode();
        if (Files.isRegularFile(file) && new ObjectMapper().readTree(Files.readString(file, StandardCharsets.UTF_8)) instanceof ObjectNode o) all = o;
        return new Remembered(file, all);
    }

    static Path folder(Path home, Path repo) throws IOException {
        return home.resolve("checks").resolve(PostgresReset.sha(repo.toRealPath().toString().toLowerCase(java.util.Locale.ROOT)).substring(0, 16));
    }

    /** Another commit of the app may work where this one didn't, so the tries begin again. */
    void at(String commit) throws IOException {
        if (all.path("commit").asText("").equals(commit)) return;
        all.put("commit", commit).remove("failed");
        write();
    }

    static Normal rule(Actions actions, Rules rules, String rule, Actions.Action a) {
        return new Normal(rule, a.name(), PostgresReset.sha(rules.definition(rule) + actions.definition(a)));
    }

    /** Doing this two times saves it two times, and the person said that this is right. */
    static Normal twice(Actions actions, Actions.Action a) {
        return new Normal("saved two times", a.name(), PostgresReset.sha("twice" + actions.definition(a)));
    }

    static Normal test(Actions actions, Actions.Check k) {
        return new Normal(null, k.name(), PostgresReset.sha(actions.definition(k.pair().a()) + actions.definition(k.pair().b()) + k.same()));
    }

    /** How many corrections of this action failed so far. */
    int corrections(String action) {
        return Math.max(0, all.path("failed").path(action).size() - 1);
    }

    /** No more tries: the first one and three corrections failed. */
    boolean givenUp(String action) {
        return corrections(action) >= CORRECTIONS;
    }

    /** The same definition that fails again is not another correction. */
    void failed(String action, String definition) throws IOException {
        ArrayNode tried = all.withObjectProperty("failed").withArrayProperty(action);
        for (JsonNode t : tried) if (t.asText().equals(definition)) return;
        tried.add(definition);
        write();
    }

    /** An action that works may be corrected again later. */
    void worked(String action) throws IOException {
        if (all.withObjectProperty("failed").remove(action) != null) write();
    }

    /** Only after the person's own answer. */
    void normal(Normal n) throws IOException {
        if (isNormal(n)) return;
        all.withArrayProperty("normal").addObject().put("rule", n.rule()).put("what", n.what()).put("definition", n.definition());
        write();
    }

    /** False when the rule, the action or the test has changed since: then the person is asked again. */
    boolean isNormal(Normal n) {
        return normal().contains(n);
    }

    List<Normal> normal() {
        List<Normal> out = new ArrayList<>();
        for (JsonNode n : all.path("normal")) out.add(new Normal(n.path("rule").isTextual() ? n.path("rule").asText() : null, n.path("what").asText(), n.path("definition").asText()));
        return out;
    }

    private void write() throws IOException {
        Files.createDirectories(file.getParent());
        Path part = file.resolveSibling("remembered.part");
        Files.writeString(part, new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(all), StandardCharsets.UTF_8);
        Files.move(part, file, StandardCopyOption.REPLACE_EXISTING);
    }
}
