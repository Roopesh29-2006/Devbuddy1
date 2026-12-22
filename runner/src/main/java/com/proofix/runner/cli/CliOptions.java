package com.proofix.runner.cli;

import com.proofix.runner.scan.Limits;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Parsed command line for {@code scan <repoPath> [--out f] [--graph g.rl] [--max-depth n] [--max-files n]
 * [--max-marker-bytes n] [--page "GET /path"]...}. {@code graph} is null unless --graph is given;
 * {@code pages} are pages to list even when the scan does not find them ("METHOD /path").
 */
public record CliOptions(Path repoPath, Path out, Path graph, Limits limits, List<String> pages) {

    public static final String USAGE =
            "usage: devbuddy-runner scan <repoPath> [--out facts.json] [--graph graph.rl] [--max-depth N] [--max-files N]"
                    + " [--max-marker-bytes N] [--page \"<METHOD> <PATH>\"]...\n"
                    + "       devbuddy-runner ask <graph.rl> uses|needs|impacted-by <NAME>\n"
                    + "       devbuddy-runner ask <graph.rl> trace <METHOD> <PATH>\n"
                    + "       devbuddy-runner ask <graph.rl> runs\n"
                    + "       devbuddy-runner ask <graph.rl> hotspots <METHOD> <PATH> [--run <id>|latest]\n"
                    + "       devbuddy-runner angio aim|measure|stepup|map|verify-agent ... (run 'angio' alone for details)";

    public static final class UsageException extends Exception {
        public UsageException(String message) {
            super(message);
        }
    }

    public static CliOptions parse(String[] args) throws UsageException {
        if (args.length < 2 || !"scan".equals(args[0])) throw new UsageException(USAGE);
        Path repo = null;
        Path out = null;
        Path graph = null;
        int maxDepth = Limits.DEFAULT_MAX_DEPTH;
        int maxFiles = Limits.DEFAULT_MAX_FILES;
        long maxMarker = Limits.DEFAULT_MAX_MARKER_BYTES;
        List<String> pages = new ArrayList<>();
        for (int i = 1; i < args.length; i++) {
            String a = args[i];
            switch (a) {
                case "--out" -> out = Path.of(value(args, ++i, a));
                case "--graph" -> {
                    String g = value(args, ++i, a);
                    if (!g.endsWith(".rl")) throw new UsageException("--graph must name a .rl file");
                    graph = Path.of(g);
                }
                case "--max-depth" -> maxDepth = (int) number(value(args, ++i, a), a);
                case "--max-files" -> maxFiles = (int) number(value(args, ++i, a), a);
                case "--max-marker-bytes" -> maxMarker = number(value(args, ++i, a), a);
                case "--page" -> pages.add(page(value(args, ++i, a)));
                default -> {
                    if (a.startsWith("--") || repo != null) throw new UsageException("unexpected argument: " + a);
                    repo = Path.of(a);
                }
            }
        }
        if (repo == null) throw new UsageException(USAGE);
        try {
            return new CliOptions(repo, out, graph, new Limits(maxDepth, maxFiles, maxMarker), List.copyOf(pages));
        } catch (IllegalArgumentException e) {
            throw new UsageException("invalid limit value");
        }
    }

    private static String page(String text) throws UsageException {
        String[] parts = text.strip().split("\\s+");
        if (parts.length != 2 || !parts[0].matches("[A-Za-z]{3,7}") || !parts[1].startsWith("/")) {
            throw new UsageException("--page must look like \"GET /path\"");
        }
        return parts[0].toUpperCase(Locale.ROOT) + " " + parts[1];
    }

    private static String value(String[] args, int i, String flag) throws UsageException {
        if (i >= args.length) throw new UsageException("missing value for " + flag);
        return args[i];
    }

    private static long number(String s, String flag) throws UsageException {
        try {
            long n = Long.parseLong(s);
            if (n < 0 || n > Integer.MAX_VALUE) throw new NumberFormatException();
            return n;
        } catch (NumberFormatException e) {
            throw new UsageException("invalid number for " + flag);
        }
    }
}
