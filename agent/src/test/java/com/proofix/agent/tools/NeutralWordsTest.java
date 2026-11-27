package com.proofix.agent.tools;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Tool names and descriptions speak of pages, steps, databases, pools and settings, never in
 * Java-only words, so a Python adapter can plug in behind the same tools later.
 */
class NeutralWordsTest {

    static final List<String> JAVA_ONLY = List.of("class", "bean", "hikari", "jpa", "hibernate", "spring", "java", "jvm",
            "servlet", "jdbc", "repository", "annotation", "controller", "method", "datastore", "maven", "gradle");

    /** Every tool the agent has (kept in step with DevBuddyAgent's list). */
    static List<AgentTool> everyTool() {
        List<AgentTool> all = new ArrayList<>(ReadTools.all(Path.of("unused.rl")));
        all.add(new StepUpTool(Path.of("unused.rl"), "http://127.0.0.1:8080", null,
                new com.proofix.agent.budget.Budget(java.time.Clock.systemUTC()), p -> false, (p, l) -> null, System.out));
        all.add(new com.proofix.agent.verdict.SetTargetTool(new com.proofix.agent.verdict.Target(),
                new com.proofix.agent.verdict.StepUps(), p -> { }));
        all.add(new com.proofix.agent.report.ReportTool(new com.proofix.agent.report.ReportValidator(Path.of("unused.rl")),
                System.out, (r, v, t) -> { }));
        return all;
    }

    static List<String> offenders(String text) {
        List<String> found = new ArrayList<>();
        String t = text.toLowerCase(Locale.ROOT);
        for (String w : JAVA_ONLY) {
            if (Pattern.compile("(^|[^a-z])" + Pattern.quote(w) + "(e?s)?([^a-z]|$)").matcher(t).find()) found.add(w);
        }
        return found;
    }

    @Test
    void namesDescriptionsAndParametersUseNeutralWords() {
        List<String> bad = new ArrayList<>();
        for (AgentTool tool : everyTool()) {
            for (String w : offenders(tool.name().replace('_', ' '))) bad.add(tool.name() + " name: " + w);
            for (String w : offenders(tool.description())) bad.add(tool.name() + " description: " + w);
            for (AgentTool.Param p : tool.params()) {
                for (String w : offenders(p.name())) bad.add(tool.name() + "." + p.name() + " name: " + w);
                for (String w : offenders(p.description())) bad.add(tool.name() + "." + p.name() + ": " + w);
            }
        }
        assertEquals(List.of(), bad);
    }

    @Test
    void theToolListIsFixed() {
        assertEquals(List.of("list_pages", "describe_page", "list_runs", "run_hotspots", "run_stepup", "set_target", "submit_report"),
                everyTool().stream().map(AgentTool::name).toList());
    }

    @Test
    void theWordCheckCatchesJavaWords() {
        assertEquals(List.of("class"), offenders("Lists every class"));
        assertEquals(List.of("hikari"), offenders("the Hikari pool"));
        assertEquals(List.of("bean", "spring"), offenders("Spring beans"));
        assertEquals(List.of(), offenders("Lists the pages, steps, databases, pools and settings"));
    }
}
