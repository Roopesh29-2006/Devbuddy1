package com.proofix.agent.setup;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * {@code devbuddy init <path-to-app-repo> [--out <file>] [--force]}: reads the app's repository (read-only,
 * nothing is built or run) and writes a commented {@code devbuddy.yml} in the current folder, never inside
 * the app's repository unless {@code --out} names a file there. An existing file is kept unless --force.
 * Exit codes: 0 written; 2 usage; 3 the repository could not be read; 4 the file could not be written.
 */
public final class InitCommand {
    private InitCommand() {}

    public static final String USAGE = "usage: devbuddy init <path-to-app-repo> [--out <file>] [--force]";

    public static int run(String[] args, Path cwd, PrintStream out, PrintStream err) {
        String repoArg = null;
        String outArg = null;
        boolean force = false;
        for (int i = 1; i < args.length; i++) {
            switch (args[i]) {
                case "--force" -> force = true;
                case "--out" -> {
                    if (i + 1 >= args.length) return usage(err, "--out needs a file");
                    outArg = args[++i];
                }
                default -> {
                    if (args[i].startsWith("--") || repoArg != null) return usage(err, "unexpected argument " + args[i]);
                    repoArg = args[i];
                }
            }
        }
        if (repoArg == null) return usage(err, "give the folder of the app's repository");
        Path repo = cwd.resolve(repoArg).toAbsolutePath().normalize();
        Path file = outArg == null ? cwd.resolve(DevBuddyConfig.FILE) : cwd.resolve(outArg);
        file = file.toAbsolutePath().normalize();
        if (outArg == null && file.startsWith(repo)) {
            err.println("init: the current folder is inside the app's repository; run init from another folder, or give "
                    + "--out <file> to write there on purpose.");
            return 2;
        }
        if (Files.exists(file) && !force) {
            err.println("init: " + file.getFileName() + " already exists; edit it, or add --force to replace it.");
            return 2;
        }
        InitDetector.Detected d;
        try {
            d = InitDetector.detect(repo);
        } catch (IOException | RuntimeException e) {
            err.println("init: the app's repository could not be read");
            return 3;
        }
        // keep the folder as the person wrote it (relative stays relative, so the file can move with them)
        String appDir = repoArg.replace('\\', '/');
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
        try {
            Files.writeString(file, ConfigWriter.write(d, appDir, windows), StandardCharsets.UTF_8);
        } catch (IOException e) {
            err.println("init: " + file.getFileName() + " could not be written");
            return 4;
        }
        out.println("Wrote " + file.getFileName() + ": " + (d.buildTool() == InitDetector.BuildTool.MAVEN ? "Maven" : "Gradle")
                + ", Spring Boot " + (d.bootVersion() == null ? "(version unknown)" : d.bootVersion())
                + ", port " + d.port() + ", Actuator " + (d.actuator() ? "yes" : "no")
                + ", " + d.endpoints().size() + " pages found.");
        for (String n : d.notes()) out.println("Note: " + n + ".");
        out.println("Review it (target, ready.healthUrl, load.targetUsers, pages.samples), then run: devbuddy test --config "
                + file.getFileName());
        return 0;
    }

    private static int usage(PrintStream err, String why) {
        err.println("init: " + why);
        err.println(USAGE);
        return 2;
    }
}
