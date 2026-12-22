package com.proofix.runner.cli;

import com.proofix.runner.config.ConfigFactsExtractor;
import com.proofix.runner.detect.MarkerReader;
import com.proofix.runner.detect.StackDetector;
import com.proofix.runner.detect.model.Detection;
import com.proofix.runner.facts.FactsBuilder;
import com.proofix.runner.facts.FactsWriter;
import com.proofix.runner.facts.model.Facts;
import com.proofix.runner.graph.store.GraphStore;
import com.proofix.runner.scan.Scanner;
import com.proofix.runner.scan.model.ScanResult;
import com.proofix.runner.scan.model.Warning;
import com.proofix.runner.secrets.SecretFiles;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Function;

/**
 * The runner command line. Exit codes: 0 success (warnings allowed), 2 usage error,
 * 3 repoPath is not a readable directory, 4 output (facts or graph) could not be written, 1 unexpected failure.
 * With --graph the graph is written first (temp file + atomic replace); if that fails, no facts are
 * written either. The graph file must be outside the scanned repository (the repo is read-only).
 * Logs contain counts, warning codes and relative paths only; never file contents.
 */
public final class Cli {

    public static final int OK = 0;
    public static final int INTERNAL_ERROR = 1;
    public static final int USAGE_ERROR = 2;
    public static final int REPO_UNREADABLE = 3;
    public static final int OUTPUT_UNWRITABLE = 4;

    private final Function<CliOptions, Scanner> scannerFactory;

    public Cli() {
        this(o -> Scanner.forRepo(o.limits()));
    }

    /** Tests inject a scanner (e.g. with a missing git executable). */
    public Cli(Function<CliOptions, Scanner> scannerFactory) {
        this.scannerFactory = scannerFactory;
    }

    public int run(String[] args, PrintStream out, PrintStream err) {
        if (args.length > 0 && "ask".equals(args[0])) return AskCommand.run(args, out, err);
        if (args.length > 0 && "angio".equals(args[0])) return AngioCommand.run(args, out, err);
        CliOptions opts;
        try {
            opts = CliOptions.parse(args);
        } catch (CliOptions.UsageException e) {
            err.println(e.getMessage());
            return USAGE_ERROR;
        }
        Path repo = opts.repoPath();
        if (!Files.isDirectory(repo) || !Files.isReadable(repo)) {
            err.println("error: repoPath is not a readable directory");
            return REPO_UNREADABLE;
        }
        if (opts.graph() != null) {
            Integer refused = checkGraphTarget(repo, opts.graph(), err);
            if (refused != null) return refused;
        }

        byte[] json;
        Facts facts;
        try {
            ScanResult scan = scannerFactory.apply(opts).scan(repo);
            Detection detection = new StackDetector(opts.limits().maxMarkerBytes()).detect(scan);
            List<Warning> secrets = SecretFiles.find(scan);
            ConfigFactsExtractor.Result config = ConfigFactsExtractor.extract(scan, detection,
                    new MarkerReader(scan.root(), opts.limits().maxMarkerBytes()), opts.pages());
            String graphFile = opts.graph() == null ? null : opts.graph().getFileName().toString();
            facts = FactsBuilder.build(scan, detection, secrets, config, graphFile);
            json = FactsWriter.toBytes(facts);
            if (opts.graph() != null) {
                try {
                    GraphStore.write(config.graph(), opts.graph());
                } catch (GraphStore.GraphStoreException e) {
                    err.println("error: " + e.getMessage());
                    return OUTPUT_UNWRITABLE;
                }
            }
        } catch (IOException | RuntimeException e) {
            err.println("error: scan failed (" + e.getClass().getSimpleName() + ")");
            return INTERNAL_ERROR;
        }

        if (opts.out() != null) {
            try {
                Files.write(opts.out(), json);
            } catch (IOException e) {
                err.println("error: could not write output file");
                return OUTPUT_UNWRITABLE;
            }
        } else {
            out.write(json, 0, json.length);
            out.flush();
        }
        summarize(facts, err);
        return OK;
    }

    /** [SEC] The graph file must not be inside the scanned repository; its directory must exist. */
    private static Integer checkGraphTarget(Path repo, Path graph, PrintStream err) {
        try {
            Path root = repo.toRealPath();
            Path parent = graph.toAbsolutePath().normalize().getParent();
            if (parent == null || !Files.isDirectory(parent)) {
                err.println("error: the --graph directory does not exist");
                return OUTPUT_UNWRITABLE;
            }
            if (parent.toRealPath().startsWith(root)) {
                err.println("error: --graph must be outside the scanned repository");
                return USAGE_ERROR;
            }
            return null;
        } catch (IOException e) {
            err.println("error: the --graph location could not be checked");
            return OUTPUT_UNWRITABLE;
        }
    }

    private static void summarize(Facts f, PrintStream err) {
        err.println("scan: " + f.scan().filesSeen() + " files via " + f.repo().fileSource()
                + ", " + f.stacks().size() + " stack(s), " + f.facts().size() + " fact(s), "
                + f.endpoints().size() + " endpoint(s)" + (f.endpointsComplete() ? "" : " (incomplete)")
                + ", graph " + f.graph().nodes() + " node(s) " + f.graph().edges() + " edge(s)"
                + (f.graph().complete() ? "" : " (incomplete)")
                + ", test target "
                + (f.testTarget().stackId() != null ? f.testTarget().stackId() : f.testTarget().status())
                + " (" + f.testTarget().reason() + ")");
        for (Warning w : f.warnings()) {
            err.println("warning: " + w.code() + (w.path() != null ? " " + w.path() : ""));
        }
    }
}
