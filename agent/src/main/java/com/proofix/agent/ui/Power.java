package com.proofix.agent.ui;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * Whether this computer runs on battery: laptops are often several times slower then, which looks like a slow app. Asked
 * right before and right after a measurement, never during it. An unknown answer gives no warning.
 */
final class Power {
    private Power() {}

    enum Source { BATTERY, MAINS, UNKNOWN }

    static final String ON_BATTERY = "Measured on battery: laptops are often much slower then, so your app can be faster than these times. "
            + "For times you can rely on, plug the laptop in and measure again.";
    static final String CHANGED = "The laptop was plugged in or unplugged during the measurement, so its speed may have changed. Measure again before you trust these times.";

    /** What to say next to a result; null when there is nothing to say. */
    static String note(Source before, Source after) {
        if (before == Source.UNKNOWN || after == Source.UNKNOWN) return before == Source.BATTERY || after == Source.BATTERY ? ON_BATTERY : null;
        if (before != after) return CHANGED;
        return before == Source.BATTERY ? ON_BATTERY : null;
    }

    static Source now() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        try {
            if (os.startsWith("windows")) {
                String root = System.getenv("SystemRoot");
                return windows(ask(List.of((root == null ? "C:\\Windows" : root) + "\\System32\\WindowsPowerShell\\v1.0\\powershell.exe", "-NoProfile", "-NonInteractive",
                        "-Command", "Add-Type -AssemblyName System.Windows.Forms; [System.Windows.Forms.SystemInformation]::PowerStatus.PowerLineStatus")));
            }
            if (os.startsWith("mac")) return mac(ask(List.of("/usr/bin/pmset", "-g", "batt")));
            return linux(Path.of("/sys/class/power_supply"));
        } catch (IOException | RuntimeException e) {
            return Source.UNKNOWN;
        }
    }

    static Source windows(String said) {
        return switch (said.strip()) {
            case "Offline" -> Source.BATTERY;
            case "Online" -> Source.MAINS;
            default -> Source.UNKNOWN;
        };
    }

    static Source mac(String said) {
        return said.contains("'Battery Power'") ? Source.BATTERY : said.contains("'AC Power'") ? Source.MAINS : Source.UNKNOWN;
    }

    /** A discharging battery of the computer itself; a mouse or a headset ("Device" scope) doesn't count. */
    static Source linux(Path supplies) throws IOException {
        if (!Files.isDirectory(supplies)) return Source.UNKNOWN;
        Source found = Source.UNKNOWN;
        try (DirectoryStream<Path> all = Files.newDirectoryStream(supplies)) {
            for (Path p : all) {
                if (read(p.resolve("scope")).equals("Device")) continue;
                String type = read(p.resolve("type"));
                if (type.equals("Battery") && read(p.resolve("status")).equals("Discharging")) return Source.BATTERY;
                if (type.equals("Battery") || type.equals("Mains")) found = Source.MAINS;
            }
        }
        return found;
    }

    private static String read(Path f) throws IOException {
        return Files.isRegularFile(f) ? Files.readString(f, StandardCharsets.UTF_8).strip() : "";
    }

    private static String ask(List<String> command) throws IOException {
        Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
        p.getOutputStream().close();
        try {
            if (!p.waitFor(8, TimeUnit.SECONDS)) return "";
            return new String(p.getInputStream().readNBytes(4000), StandardCharsets.UTF_8);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        } finally {
            p.destroyForcibly();
        }
    }
}
