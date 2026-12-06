package com.proofix.agent.setup;

import java.io.PrintStream;
import java.nio.file.Path;

/**
 * The commands besides {@code chat}: {@code init}, {@code verify-host} and {@code test}. None of them calls the model.
 */
public final class Commands {
    private Commands() {}

    public static final String USAGE = """
            usage: devbuddy init <path-to-app-repo> [--out <file>] [--force]
                   devbuddy verify-host <https-url>
                   devbuddy test --config devbuddy.yml [--i-own-this-host]
                   devbuddy chat ...   (see chat --help)""";

    public static int run(String[] args, PrintStream out, PrintStream err) {
        Path cwd = Path.of("").toAbsolutePath();
        return switch (args[0]) {
            case "init" -> InitCommand.run(args, cwd, out, err);
            case "verify-host" -> {
                try {
                    yield VerifyHostCommand.run(args, new com.proofix.runner.angio.RemoteHostCheck(
                            com.proofix.runner.angio.AngioPaths.fromSystem().hosts()), out, err);
                } catch (com.proofix.runner.angio.AngioException e) {
                    err.println("verify-host: " + e.getMessage());
                    yield 1;
                }
            }
            default -> {
                err.println("devbuddy: unknown command " + args[0]);
                err.println(USAGE);
                yield 2;
            }
        };
    }
}
