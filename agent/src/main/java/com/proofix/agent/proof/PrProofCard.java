package com.proofix.agent.proof;

import com.proofix.agent.Thresholds;
import com.proofix.agent.journey.JourneyResult;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * PR Proof Card Generator: produces a self-contained GitHub-flavored Markdown summary and an inline
 * SVG before-vs-after proof card ({@code p95 before -> after}, {@code % improvement},
 * {@code tests passed}, {@code verdict: PROVEN / IMPROVED / BROKE SOMETHING}, and estimated cloud
 * scaling impact) from any proof, experiment, load-test, or multi-step journey comparison.
 */
public final class PrProofCard {
    private PrProofCard() {}

    /** Baseline fleet assumptions used for deterministic cloud scaling impact estimation. */
    public static final int DEFAULT_BASELINE_INSTANCES = 4;
    public static final double DEFAULT_MONTHLY_COST_PER_INSTANCE_USD = 70.0;

    /** Normalized input for generating a PR Proof Card from any proof or load-test run. */
    public record Input(
            String title,
            String page,
            String verdict,
            Double beforeP95Ms,
            Double afterP95Ms,
            Integer targetP95Ms,
            Integer users,
            Double beforeRps,
            Double afterRps,
            Double beforeErrorShare,
            Double afterErrorShare,
            Integer testsPassed,
            Integer testsTotal,
            String testsSummary,
            List<String> broke,
            String beforeRunId,
            String afterRunId) {

        public Input {
            title = (title == null || title.isBlank()) ? "Performance Proof" : title.strip();
            page = (page == null || page.isBlank()) ? "Target endpoint" : page.strip();
            verdict = (verdict == null || verdict.isBlank()) ? ProofVerdict.Kind.NOT_COMPARED.label : verdict.strip().toUpperCase(Locale.ROOT);
            broke = broke == null ? List.of() : List.copyOf(broke);
        }
    }

    /** Deterministic estimate of cloud fleet & cost impact derived from latency/throughput gains. */
    public record CloudImpact(
            double improvementPct,
            double throughputMultiplier,
            int estimatedInstancesBefore,
            int estimatedInstancesAfter,
            int instancesSaved,
            double monthlySavingsUsd,
            String summary) {

        public Map<String, Object> toJson() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("improvementPct", round1(improvementPct));
            m.put("throughputMultiplier", round2(throughputMultiplier));
            m.put("estimatedInstancesBefore", estimatedInstancesBefore);
            m.put("estimatedInstancesAfter", estimatedInstancesAfter);
            m.put("instancesSaved", instancesSaved);
            m.put("monthlySavingsUsd", round1(monthlySavingsUsd));
            m.put("summary", summary);
            return m;
        }
    }

    /** Generated proof card containing both Markdown and inline SVG representations. */
    public record Card(
            String verdict,
            Double improvementPct,
            CloudImpact cloudImpact,
            String markdown,
            String svg) {

        public Map<String, Object> toJson() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("verdict", verdict);
            if (improvementPct != null) m.put("improvementPct", round1(improvementPct));
            m.put("cloudImpact", cloudImpact.toJson());
            m.put("markdown", markdown);
            m.put("svg", svg);
            return m;
        }
    }

    /** Generates both the Markdown summary and inline SVG proof card. */
    public static Card generate(Input input) {
        if (input == null) throw new IllegalArgumentException("input must not be null");
        Double improvementPct = computeImprovementPct(input.beforeP95Ms(), input.afterP95Ms());
        CloudImpact impact = estimateCloudImpact(input, improvementPct);
        String md = renderMarkdown(input, improvementPct, impact);
        String svg = renderSvg(input, improvementPct, impact);
        return new Card(input.verdict(), improvementPct, impact, md, svg);
    }

    /** Generates only the self-contained Markdown PR proof summary. */
    public static String toMarkdown(Input input) {
        return generate(input).markdown();
    }

    /** Generates only the self-contained inline SVG proof card. */
    public static String toSvg(Input input) {
        return generate(input).svg();
    }

    /** Builds a {@link PrProofCard.Input} directly from a {@link ProofVerdict.Result}. */
    public static Input fromProof(
            ProofVerdict.Result result,
            String title,
            String page,
            int targetP95Ms,
            Integer testsPassed,
            Integer testsTotal,
            String testsSummary) {
        if (result == null) throw new IllegalArgumentException("result must not be null");
        return new Input(
                title,
                page,
                result.kind().label,
                result.beforeP95(),
                result.afterP95(),
                targetP95Ms,
                result.users(),
                null,
                null,
                null,
                null,
                testsPassed,
                testsTotal,
                testsSummary,
                result.broke(),
                result.beforeRunId(),
                result.afterRunId());
    }

    /** Builds a {@link PrProofCard.Input} from the {@code Map<String, Object>} returned by {@link ProveTool}. */
    public static Input fromProofMap(Map<?, ?> proveResult, int targetP95Ms) {
        if (proveResult == null) throw new IllegalArgumentException("proveResult must not be null");
        String title = str(proveResult.get("what"), "Proof run");
        String page = str(proveResult.get("page"), "Target endpoint");
        String verdict = str(proveResult.get("result"), ProofVerdict.Kind.NOT_COMPARED.label);
        Double beforeP95 = dblObj(proveResult.get("beforeP95Ms"));
        Double afterP95 = dblObj(proveResult.get("afterP95Ms"));
        Integer users = intObj(proveResult.get("comparedAtUsers"));
        List<String> broke = new ArrayList<>();
        if (proveResult.get("broke") instanceof List<?> bl) {
            for (Object o : bl) if (o instanceof String s) broke.add(s);
        }
        Integer testsPassed = null;
        Integer testsTotal = null;
        String testsSummary = null;
        if (proveResult.get("testsAfter") instanceof Map<?, ?> ta) {
            testsPassed = intObj(ta.get("passed"));
            Integer failed = intObj(ta.get("failed"));
            Integer skipped = intObj(ta.get("skipped"));
            if (testsPassed != null) {
                testsTotal = testsPassed + (failed == null ? 0 : failed) + (skipped == null ? 0 : skipped);
            }
            if (ta.get("summary") instanceof String s) testsSummary = s;
        }
        String beforeRunId = lastString(proveResult.get("beforeRunIds"));
        String afterRunId = lastString(proveResult.get("afterRunIds"));
        return new Input(
                title, page, verdict, beforeP95, afterP95, targetP95Ms, users,
                null, null, null, null,
                testsPassed, testsTotal, testsSummary, broke, beforeRunId, afterRunId);
    }

    /**
     * Builds a {@link PrProofCard.Input} from any before-vs-after load-test numbers, automatically
     * computing the verdict ({@code PROVEN}, {@code IMPROVED}, {@code NO REAL CHANGE}, {@code WORSE},
     * or {@code BROKE SOMETHING}).
     */
    public static Input fromLoadRun(
            String title,
            String page,
            double beforeP95Ms,
            double afterP95Ms,
            int targetP95Ms,
            int users,
            Double beforeRps,
            Double afterRps,
            Integer testsPassed,
            Integer testsTotal) {
        List<String> broke = new ArrayList<>();
        boolean testsRan = testsPassed != null && testsTotal != null && testsTotal > 0;
        if (testsRan && testsPassed < testsTotal) {
            broke.add((testsTotal - testsPassed) + " of " + testsTotal + " tests failed");
        }
        String verdict = computeVerdict(beforeP95Ms, afterP95Ms, targetP95Ms, testsRan, broke);
        String testsSummary = testsRan ? (testsPassed + "/" + testsTotal + " passed") : "Not run";
        return new Input(
                title, page, verdict, beforeP95Ms, afterP95Ms, targetP95Ms, users,
                beforeRps, afterRps, null, null,
                testsPassed, testsTotal, testsSummary, broke, null, null);
    }

    /** Builds a {@link PrProofCard.Input} from two multi-step {@link JourneyResult} runs. */
    public static Input fromJourneyComparison(
            String title,
            JourneyResult before,
            JourneyResult after,
            int targetP95Ms,
            Integer testsPassed,
            Integer testsTotal) {
        if (before == null || after == null) {
            throw new IllegalArgumentException("before and after journey results must not be null");
        }
        List<String> broke = new ArrayList<>();
        if (before.failedJourneys() == 0 && after.failedJourneys() > 0) {
            broke.add("after journey had " + after.failedJourneys() + " failed flows where before had none");
        }
        boolean testsRan = testsPassed != null && testsTotal != null && testsTotal > 0;
        if (testsRan && testsPassed < testsTotal) {
            broke.add((testsTotal - testsPassed) + " of " + testsTotal + " tests failed");
        }
        String verdict = computeVerdict(before.journeyP95Ms(), after.journeyP95Ms(), targetP95Ms, testsRan, broke);
        String testsSummary = testsRan ? (testsPassed + "/" + testsTotal + " passed") : "Not run";
        return new Input(
                title,
                "Journey: " + after.name() + " (" + after.steps().size() + " steps)",
                verdict,
                before.journeyP95Ms(),
                after.journeyP95Ms(),
                targetP95Ms,
                after.virtualUsers(),
                before.totalRps(),
                after.totalRps(),
                before.journeyErrorShare(),
                after.journeyErrorShare(),
                testsPassed,
                testsTotal,
                testsSummary,
                broke,
                null,
                null);
    }

    static String computeVerdict(double beforeP95Ms, double afterP95Ms, int targetP95Ms, boolean testsRan, List<String> broke) {
        if (broke != null && !broke.isEmpty()) return ProofVerdict.Kind.BROKE_SOMETHING.label;
        if (beforeP95Ms <= 0) return ProofVerdict.Kind.NOT_COMPARED.label;
        double change = (afterP95Ms - beforeP95Ms) / beforeP95Ms;
        boolean meetsTarget = targetP95Ms <= 0 || afterP95Ms <= targetP95Ms;
        if (change <= -Thresholds.FIX_MIN_IMPROVEMENT) {
            return (meetsTarget && testsRan) ? ProofVerdict.Kind.PROVEN.label : ProofVerdict.Kind.IMPROVED.label;
        }
        if (change >= Thresholds.FIX_MIN_IMPROVEMENT) {
            return ProofVerdict.Kind.WORSE.label;
        }
        return ProofVerdict.Kind.NO_REAL_CHANGE.label;
    }

    /** Positive percentage means faster (e.g., 500 ms -> 150 ms = +70.0%). Negative means slower. */
    static Double computeImprovementPct(Double beforeP95Ms, Double afterP95Ms) {
        if (beforeP95Ms == null || afterP95Ms == null || beforeP95Ms <= 0) return null;
        return ((beforeP95Ms - afterP95Ms) / beforeP95Ms) * 100.0;
    }

    static CloudImpact estimateCloudImpact(Input input, Double improvementPct) {
        if (ProofVerdict.Kind.BROKE_SOMETHING.label.equals(input.verdict())) {
            return new CloudImpact(
                    improvementPct == null ? 0.0 : improvementPct,
                    1.0,
                    DEFAULT_BASELINE_INSTANCES,
                    DEFAULT_BASELINE_INSTANCES,
                    0,
                    0.0,
                    "Blocked: regression detected; do not scale down until fixed.");
        }
        double multiplier = 1.0;
        if (input.beforeRps() != null && input.afterRps() != null && input.beforeRps() > 0) {
            multiplier = input.afterRps() / input.beforeRps();
        } else if (input.beforeP95Ms() != null && input.afterP95Ms() != null && input.beforeP95Ms() > 0 && input.afterP95Ms() > 0) {
            multiplier = input.beforeP95Ms() / input.afterP95Ms();
        }
        multiplier = Math.max(0.25, Math.min(multiplier, 10.0));
        double imp = improvementPct == null ? 0.0 : improvementPct;

        int beforeInst = DEFAULT_BASELINE_INSTANCES;
        int afterInst = Math.max(1, (int) Math.ceil(beforeInst / multiplier));
        int saved = beforeInst - afterInst;
        double monthlySavings = saved * DEFAULT_MONTHLY_COST_PER_INSTANCE_USD;

        String summary;
        if (saved > 0) {
            summary = String.format(Locale.ROOT,
                    "~%.1fx capacity headroom: %d -> %d instances (-%d, ~$%.0f/mo est. savings)",
                    multiplier, beforeInst, afterInst, saved, monthlySavings);
        } else if (multiplier > 1.05) {
            summary = String.format(Locale.ROOT,
                    "~%.1fx capacity headroom on existing %d-instance fleet",
                    multiplier, beforeInst);
        } else if (multiplier < 0.90) {
            int extra = afterInst - beforeInst;
            summary = String.format(Locale.ROOT,
                    "Capacity reduced (~%.2fx): may require +%d instances (+~$%.0f/mo)",
                    multiplier, Math.max(1, extra), Math.max(1, extra) * DEFAULT_MONTHLY_COST_PER_INSTANCE_USD);
        } else {
            summary = "Neutral cloud scaling impact (fleet size unchanged).";
        }
        return new CloudImpact(imp, multiplier, beforeInst, afterInst, saved, monthlySavings, summary);
    }

    private static String renderMarkdown(Input in, Double improvementPct, CloudImpact impact) {
        StringBuilder md = new StringBuilder();
        md.append("## DevBuddy Performance Proof Card - ").append(in.verdict()).append("\n\n");
        md.append("**Change:** ").append(in.title())
                .append(" | **Target:** `").append(in.page()).append("`");
        if (in.users() != null) {
            md.append(" | **Load:** ").append(in.users()).append(" concurrent users");
        }
        md.append("\n\n");

        md.append("| Metric | Before | After | Delta |\n");
        md.append("| :--- | ---: | ---: | ---: |\n");
        md.append("| **p95 Latency** | ")
                .append(fmtMs(in.beforeP95Ms())).append(" | ")
                .append(fmtMs(in.afterP95Ms())).append(" | ")
                .append(fmtImprovement(improvementPct)).append(" |\n");
        if (in.targetP95Ms() != null && in.targetP95Ms() > 0) {
            String targetStatus = (in.afterP95Ms() != null && in.afterP95Ms() <= in.targetP95Ms()) ? "Within target" : "Above target";
            md.append("| **Target p95** | ")
                    .append(in.targetP95Ms()).append(" ms | ")
                    .append(fmtMs(in.afterP95Ms())).append(" | ")
                    .append(targetStatus).append(" |\n");
        }
        if (in.beforeRps() != null || in.afterRps() != null) {
            String rpsDelta = (in.beforeRps() != null && in.afterRps() != null && in.beforeRps() > 0)
                    ? String.format(Locale.ROOT, "%+.1f%%", ((in.afterRps() - in.beforeRps()) / in.beforeRps()) * 100.0)
                    : "-";
            md.append("| **Throughput** | ")
                    .append(fmtRps(in.beforeRps())).append(" | ")
                    .append(fmtRps(in.afterRps())).append(" | ")
                    .append(rpsDelta).append(" |\n");
        }
        if (in.beforeErrorShare() != null || in.afterErrorShare() != null) {
            md.append("| **Error Rate** | ")
                    .append(fmtPct(in.beforeErrorShare())).append(" | ")
                    .append(fmtPct(in.afterErrorShare())).append(" | ")
                    .append(in.afterErrorShare() != null && in.afterErrorShare() == 0.0 ? "Clean" : "Check").append(" |\n");
        }
        md.append("| **Tests** | - | ").append(testsText(in)).append(" | ")
                .append(testsBadge(in)).append(" |\n");
        md.append("| **Verdict** | - | **").append(in.verdict()).append("** | ")
                .append(verdictNote(in.verdict())).append(" |\n\n");

        md.append("**Estimated Cloud Scaling Impact:** ").append(impact.summary()).append("\n");

        if (!in.broke().isEmpty()) {
            md.append("\n> **What broke:**\n");
            for (String b : in.broke()) {
                md.append("> - ").append(b).append("\n");
            }
        }
        if (in.beforeRunId() != null || in.afterRunId() != null) {
            md.append("\n<sub>Runs: before `")
                    .append(in.beforeRunId() == null ? "none" : in.beforeRunId())
                    .append("` | after `")
                    .append(in.afterRunId() == null ? "none" : in.afterRunId())
                    .append("` - generated by DevBuddy</sub>\n");
        }
        return md.toString();
    }

    private static String renderSvg(Input in, Double improvementPct, CloudImpact impact) {
        String accent = verdictColor(in.verdict());
        String pillBg = verdictBg(in.verdict());
        double bMs = in.beforeP95Ms() == null ? 0.0 : Math.max(0.0, in.beforeP95Ms());
        double aMs = in.afterP95Ms() == null ? 0.0 : Math.max(0.0, in.afterP95Ms());
        double maxMs = Math.max(1.0, Math.max(bMs, aMs));
        int maxBarWidth = 340;
        int beforeBarW = (bMs <= 0) ? 4 : Math.max(8, (int) Math.round((bMs / maxMs) * maxBarWidth));
        int afterBarW = (aMs <= 0) ? 4 : Math.max(8, (int) Math.round((aMs / maxMs) * maxBarWidth));

        String impText = fmtImprovement(improvementPct);
        String testsVal = testsText(in);
        String loadLabel = in.users() != null ? (in.users() + " concurrent users") : "Load comparison";
        String targetLine = (in.targetP95Ms() != null && in.targetP95Ms() > 0)
                ? ("Target p95: " + in.targetP95Ms() + " ms")
                : "Before vs After";

        StringBuilder svg = new StringBuilder();
        svg.append("<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 720 300\" width=\"720\" height=\"300\" role=\"img\" aria-label=\"DevBuddy PR Proof Card\">\n");
        svg.append("  <defs>\n");
        svg.append("    <linearGradient id=\"bg\" x1=\"0\" y1=\"0\" x2=\"1\" y2=\"1\">\n");
        svg.append("      <stop offset=\"0%\" stop-color=\"#0f172a\"/>\n");
        svg.append("      <stop offset=\"100%\" stop-color=\"#1e293b\"/>\n");
        svg.append("    </linearGradient>\n");
        svg.append("  </defs>\n");
        svg.append("  <rect x=\"0\" y=\"0\" width=\"720\" height=\"300\" rx=\"14\" fill=\"url(#bg)\" stroke=\"#334155\" stroke-width=\"1.5\"/>\n");

        // Header
        svg.append("  <text x=\"28\" y=\"36\" fill=\"#94a3b8\" font-family=\"system-ui,-apple-system,Segoe UI,sans-serif\" font-size=\"12\" font-weight=\"600\" letter-spacing=\"1\">DEVBUDDY PR PROOF CARD</text>\n");
        svg.append("  <text x=\"28\" y=\"62\" fill=\"#f8fafc\" font-family=\"system-ui,-apple-system,Segoe UI,sans-serif\" font-size=\"18\" font-weight=\"700\">")
                .append(escXml(truncate(in.title() + " - " + in.page(), 56))).append("</text>\n");

        // Verdict pill
        svg.append("  <rect x=\"512\" y=\"24\" width=\"180\" height=\"32\" rx=\"16\" fill=\"").append(pillBg).append("\" stroke=\"").append(accent).append("\" stroke-width=\"1.5\"/>\n");
        svg.append("  <text x=\"602\" y=\"45\" text-anchor=\"middle\" fill=\"").append(accent).append("\" font-family=\"system-ui,-apple-system,Segoe UI,sans-serif\" font-size=\"13\" font-weight=\"700\">")
                .append(escXml(in.verdict())).append("</text>\n");

        // Divider
        svg.append("  <line x1=\"28\" y1=\"80\" x2=\"692\" y2=\"80\" stroke=\"#334155\" stroke-width=\"1\"/>\n");

        // Left: p95 before -> after bars
        svg.append("  <text x=\"28\" y=\"104\" fill=\"#cbd5e1\" font-family=\"system-ui,-apple-system,Segoe UI,sans-serif\" font-size=\"12\" font-weight=\"600\">p95 Latency (")
                .append(escXml(loadLabel)).append(" | ").append(escXml(targetLine)).append(")</text>\n");

        // Before bar
        svg.append("  <text x=\"28\" y=\"132\" fill=\"#94a3b8\" font-family=\"system-ui,-apple-system,Segoe UI,sans-serif\" font-size=\"12\">Before</text>\n");
        svg.append("  <rect x=\"84\" y=\"118\" width=\"").append(beforeBarW).append("\" height=\"20\" rx=\"5\" fill=\"#64748b\"/>\n");
        svg.append("  <text x=\"").append(84 + beforeBarW + 10).append("\" y=\"133\" fill=\"#e2e8f0\" font-family=\"system-ui,-apple-system,Segoe UI,sans-serif\" font-size=\"13\" font-weight=\"600\">")
                .append(escXml(fmtMs(in.beforeP95Ms()))).append("</text>\n");

        // After bar
        svg.append("  <text x=\"28\" y=\"166\" fill=\"#94a3b8\" font-family=\"system-ui,-apple-system,Segoe UI,sans-serif\" font-size=\"12\">After</text>\n");
        svg.append("  <rect x=\"84\" y=\"152\" width=\"").append(afterBarW).append("\" height=\"20\" rx=\"5\" fill=\"").append(accent).append("\"/>\n");
        svg.append("  <text x=\"").append(84 + afterBarW + 10).append("\" y=\"167\" fill=\"#f8fafc\" font-family=\"system-ui,-apple-system,Segoe UI,sans-serif\" font-size=\"13\" font-weight=\"700\">")
                .append(escXml(fmtMs(in.afterP95Ms()))).append("</text>\n");

        // Right summary tiles: Improvement % + Tests
        svg.append("  <rect x=\"512\" y=\"96\" width=\"180\" height=\"84\" rx=\"10\" fill=\"#0b1220\" stroke=\"#334155\" stroke-width=\"1\"/>\n");
        svg.append("  <text x=\"602\" y=\"118\" text-anchor=\"middle\" fill=\"#94a3b8\" font-family=\"system-ui,-apple-system,Segoe UI,sans-serif\" font-size=\"11\" font-weight=\"600\">p95 IMPROVEMENT</text>\n");
        svg.append("  <text x=\"602\" y=\"150\" text-anchor=\"middle\" fill=\"").append(accent).append("\" font-family=\"system-ui,-apple-system,Segoe UI,sans-serif\" font-size=\"26\" font-weight=\"800\">")
                .append(escXml(impText)).append("</text>\n");
        svg.append("  <text x=\"602\" y=\"170\" text-anchor=\"middle\" fill=\"#cbd5e1\" font-family=\"system-ui,-apple-system,Segoe UI,sans-serif\" font-size=\"11\">Tests: ")
                .append(escXml(truncate(testsVal, 22))).append("</text>\n");

        // Footer: Cloud Scaling Impact
        svg.append("  <rect x=\"28\" y=\"204\" width=\"664\" height=\"72\" rx=\"10\" fill=\"#0b1220\" stroke=\"#334155\" stroke-width=\"1\"/>\n");
        svg.append("  <text x=\"44\" y=\"228\" fill=\"#94a3b8\" font-family=\"system-ui,-apple-system,Segoe UI,sans-serif\" font-size=\"11\" font-weight=\"600\" letter-spacing=\"0.6\">ESTIMATED CLOUD SCALING IMPACT</text>\n");
        svg.append("  <text x=\"44\" y=\"254\" fill=\"#e2e8f0\" font-family=\"system-ui,-apple-system,Segoe UI,sans-serif\" font-size=\"14\" font-weight=\"600\">")
                .append(escXml(truncate(impact.summary(), 80))).append("</text>\n");
        svg.append("</svg>");
        return svg.toString();
    }

    private static String verdictColor(String verdict) {
        return switch (verdict) {
            case "PROVEN" -> "#22c55e";
            case "IMPROVED" -> "#38bdf8";
            case "BROKE SOMETHING", "WORSE" -> "#f87171";
            default -> "#fbbf24";
        };
    }

    private static String verdictBg(String verdict) {
        return switch (verdict) {
            case "PROVEN" -> "#052e16";
            case "IMPROVED" -> "#082f49";
            case "BROKE SOMETHING", "WORSE" -> "#450a0a";
            default -> "#422006";
        };
    }

    private static String verdictNote(String verdict) {
        return switch (verdict) {
            case "PROVEN" -> "Target met and tests passed";
            case "IMPROVED" -> "Faster p95";
            case "BROKE SOMETHING" -> "Regression detected";
            case "WORSE" -> "Latency regressed";
            default -> "Inconclusive or unchanged";
        };
    }

    private static String testsText(Input in) {
        if (in.testsSummary() != null && !in.testsSummary().isBlank()) return in.testsSummary();
        if (in.testsPassed() != null && in.testsTotal() != null) {
            return in.testsPassed() + "/" + in.testsTotal() + " passed";
        }
        if (in.testsPassed() != null) return in.testsPassed() + " passed";
        return "Not run";
    }

    private static String testsBadge(Input in) {
        if (in.testsPassed() != null && in.testsTotal() != null && in.testsTotal() > 0) {
            return in.testsPassed().equals(in.testsTotal()) ? "PASS" : "FAIL";
        }
        return in.testsSummary() != null && in.testsSummary().toLowerCase(Locale.ROOT).contains("pass") ? "PASS" : "SKIPPED";
    }

    private static String fmtMs(Double v) {
        if (v == null) return "n/a";
        return Math.round(v) + " ms";
    }

    private static String fmtRps(Double v) {
        if (v == null) return "n/a";
        return String.format(Locale.ROOT, "%.1f req/s", v);
    }

    private static String fmtPct(Double share) {
        if (share == null) return "n/a";
        return String.format(Locale.ROOT, "%.1f%%", share * 100.0);
    }

    private static String fmtImprovement(Double pct) {
        if (pct == null) return "n/a";
        long rounded = Math.round(pct);
        if (rounded > 0) return "-" + rounded + "% faster";
        if (rounded < 0) return "+" + Math.abs(rounded) + "% slower";
        return "0% change";
    }

    private static String escXml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    private static String truncate(String s, int max) {
        if (s == null || s.length() <= max) return s == null ? "" : s;
        return s.substring(0, Math.max(0, max - 3)) + "...";
    }

    private static String str(Object o, String fallback) {
        return o instanceof String s && !s.isBlank() ? s : fallback;
    }

    private static Double dblObj(Object o) {
        return o instanceof Number n ? n.doubleValue() : null;
    }

    private static Integer intObj(Object o) {
        return o instanceof Number n ? n.intValue() : null;
    }

    private static String lastString(Object o) {
        if (o instanceof List<?> l && !l.isEmpty() && l.get(l.size() - 1) instanceof String s) return s;
        return null;
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
