package com.proofix.runner.graph;

import com.proofix.runner.config.ConfigContext;
import com.proofix.runner.scan.WarningCodes;
import com.proofix.runner.scan.model.ScannedFile;
import com.proofix.runner.scan.model.Warning;
import com.proofix.runner.source.JavaSources;
import com.proofix.runner.source.SafeJavaParser;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * The graph's own pass over the Java sources: every {@code *.java} below {@code src/main/java} of
 * the backend Maven modules (the same allowlist as the endpoint passes), one file at a time,
 * keeping only {@link GraphSummary} values. Reads go through {@link ConfigContext#read}
 * (PathGuard'd scan entries, MarkerReader). Parser messages are never kept.
 */
public final class GraphSources {
    private GraphSources() {}

    public static final int MAX_PARSED = 5000;

    static final String LIMIT_MESSAGE = "too many Java sources for the code graph; the rest are not in it";
    static final String NOT_COVERED_MESSAGE =
            "async, event, scheduled, AOP or reflective calls found; the graph cannot see those calls";
    static final String NOT_COVERED_KOTLIN = "Kotlin sources are not parsed; their calls are not in the graph";

    /** complete is false when a source was not read or parsed, a limit was hit, or calls are not covered. */
    public record Result(List<SourceUnit> units, boolean complete) {
        public Result {
            units = List.copyOf(units);
        }
    }

    public static Result read(ConfigContext ctx, List<JavaSources.Module> modules, int maxParsed) {
        List<SourceUnit> units = new ArrayList<>();
        boolean complete = !modules.isEmpty();
        List<ScannedFile> all = ctx.scan().files().stream().sorted(Comparator.comparing(ScannedFile::path)).toList();
        for (JavaSources.Module m : modules) {
            String prefix = ConfigContext.join(m.dir(), "src/main/");
            ScannedFile kt = all.stream().filter(f -> f.path().startsWith(prefix) && f.fileName().endsWith(".kt"))
                    .findFirst().orElse(null);
            if (kt != null) {
                ctx.warn(new Warning(WarningCodes.GRAPH_NOT_COVERED, kt.path(), NOT_COVERED_KOTLIN));
                complete = false;
            }
        }
        SafeJavaParser parser = new SafeJavaParser();
        int parsed = 0;
        for (ScannedFile f : all) {
            JavaSources.Module m = JavaSources.moduleOf(modules, f);
            if (m == null) continue;
            if (parsed >= maxParsed) {
                ctx.warn(new Warning(WarningCodes.GRAPH_LIMIT_HIT, null, LIMIT_MESSAGE));
                complete = false;
                break;
            }
            ConfigContext.Source src = ctx.read(f);
            if (src == null) { // too large or unreadable (MarkerReader warned)
                complete = false;
                continue;
            }
            parsed++;
            String text = new String(src.data().bytes(), StandardCharsets.UTF_8);
            if (GraphRules.NOT_COVERED_TOKENS.stream().anyMatch(text::contains)) {
                ctx.warn(new Warning(WarningCodes.GRAPH_NOT_COVERED, src.path(), NOT_COVERED_MESSAGE));
                complete = false;
            }
            GraphSummary summary = null;
            Integer line = null;
            SafeJavaParser.Outcome o = parser.parse(src.data().bytes());
            if (o instanceof SafeJavaParser.Parsed p) {
                try {
                    summary = GraphSummarizer.summarize(p.unit());
                } catch (RuntimeException | StackOverflowError e) {
                    summary = null; // e is ignored: its message can quote the source
                }
            } else if (o instanceof SafeJavaParser.Failed fl) {
                line = fl.line();
            }
            if (summary == null) {
                // Same warning as the endpoint passes, so a file both passes parse is reported once.
                ctx.warn(new Warning(WarningCodes.SOURCE_UNPARSEABLE, null, src.path(), line,
                        SafeJavaParser.UNPARSEABLE_MESSAGE));
                complete = false;
                continue;
            }
            units.add(new SourceUnit(src.path(), src.data().sha256(), m.dir(), m.stackPath(), summary));
        }
        return new Result(units, complete);
    }
}
