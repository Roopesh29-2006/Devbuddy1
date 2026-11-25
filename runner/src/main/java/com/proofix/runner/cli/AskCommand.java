package com.proofix.runner.cli;

import com.proofix.runner.facts.FactsWriter;
import com.proofix.runner.graph.store.GraphQueries;
import com.proofix.runner.graph.store.GraphStore;
import com.proofix.runner.graph.store.RunQueries;

import java.io.PrintStream;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * {@code ask <graph.rl> <question> [args]}: deterministic answers from a graph written by
 * {@code scan --graph}. JSON on stdout. Exit codes: 0 answered (possibly with no answers),
 * 2 usage error, 3 graph missing, unreadable or not a DevBuddy graph, 1 unexpected failure.
 * The graph is opened read-only and never written ({@code scan} creates it; {@code angio map}
 * and {@code angio stepup} add measured runs to it).
 *
 * <p>{@code runs} and {@code hotspots <METHOD> <PATH> [--run <id>|latest]} answer from the runs
 * {@code angio map} stored; their JSON carries a plain-English {@code summary}, which is also
 * printed on stderr.
 */
final class AskCommand {
    private AskCommand() {}

    static final int GRAPH_UNREADABLE = 3;

    static int run(String[] args, PrintStream out, PrintStream err) {
        if (args.length < 3) {
            err.println(CliOptions.USAGE);
            return Cli.USAGE_ERROR;
        }
        Path graph = Path.of(args[1]);
        List<String> rest = Arrays.asList(args).subList(3, args.length);
        boolean runQuestion = args[2].equals("runs") || args[2].equals("hotspots");
        Map<String, Object> answer;
        try {
            answer = switch (args[2]) {
                case "runs" -> {
                    if (!rest.isEmpty()) throw new GraphQueries.QuestionException("runs takes no arguments");
                    yield RunQueries.runs(graph);
                }
                case "hotspots" -> hotspots(graph, rest);
                default -> GraphQueries.ask(graph, args[2], rest);
            };
        } catch (GraphQueries.QuestionException e) {
            err.println("error: " + e.getMessage());
            err.println(CliOptions.USAGE);
            return Cli.USAGE_ERROR;
        } catch (GraphStore.GraphStoreException e) {
            err.println("error: " + e.getMessage());
            return GRAPH_UNREADABLE;
        } catch (RuntimeException e) {
            err.println("error: ask failed (" + e.getClass().getSimpleName() + ")");
            return Cli.INTERNAL_ERROR;
        }
        byte[] json = FactsWriter.toBytesInOrder(answer);
        out.write(json, 0, json.length);
        out.flush();
        if (runQuestion) {
            err.println(answer.get("summary"));
            return Cli.OK;
        }
        List<?> answers = (List<?>) answer.get("answers");
        err.println("ask: " + answers.size() + " answer(s)" + (Boolean.TRUE.equals(answer.get("truncated")) ? " (truncated)" : ""));
        return Cli.OK;
    }

    /** {@code <METHOD> <PATH> [--run <id>|latest]}. */
    private static Map<String, Object> hotspots(Path graph, List<String> rest)
            throws GraphQueries.QuestionException, GraphStore.GraphStoreException {
        String run = null;
        if (rest.size() == 4 && rest.get(2).equals("--run")) run = rest.get(3);
        else if (rest.size() != 2) throw new GraphQueries.QuestionException("hotspots needs <METHOD> <PATH> [--run <id>|latest]");
        if (!rest.get(1).startsWith("/")) throw new GraphQueries.QuestionException("hotspots needs <METHOD> <PATH>");
        return RunQueries.hotspots(graph, rest.get(0), rest.get(1), run);
    }
}
