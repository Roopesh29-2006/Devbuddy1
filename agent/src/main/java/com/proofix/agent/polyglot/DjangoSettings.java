package com.proofix.agent.polyglot;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Finds a Django project's settings files by name. Nothing is run, and DevBuddy never chooses one itself. */
final class DjangoSettings {
    private DjangoSettings() {}

    static final String NAME = "DJANGO_SETTINGS_MODULE";
    private static final Pattern DEFAULT = Pattern.compile(NAME + "['\"]\\s*,\\s*['\"]([\\w.]+)['\"]");
    private static final Pattern DEVELOPMENT = Pattern.compile("(^|_)(dev|devel|develop|development|local)(_|$)");

    /** Development settings beside the ones {@code manage.py} uses by default, as module names. */
    static List<String> forDevelopment(Path managePy) {
        try {
            Matcher m = DEFAULT.matcher(Files.readString(managePy));
            if (!m.find()) return List.of();
            String used = m.group(1);
            Path base = managePy.getParent();
            Path asPackage = base.resolve(used.replace('.', '/'));
            boolean isPackage = Files.isDirectory(asPackage);
            Path folder = isPackage ? asPackage : asPackage.getParent();
            int dot = used.lastIndexOf('.');
            String prefix = isPackage ? used + "." : dot < 0 ? "" : used.substring(0, dot + 1);
            boolean settingsFolder = folder.getFileName() != null && folder.getFileName().toString().contains("settings");
            try (Stream<Path> files = Files.list(folder)) {
                return files.map(f -> f.getFileName().toString()).filter(n -> n.endsWith(".py")).map(n -> n.substring(0, n.length() - 3))
                        .filter(n -> n.matches("\\w+") && DEVELOPMENT.matcher(n).find() && (settingsFolder || n.contains("settings")))
                        .map(n -> prefix + n).filter(n -> !n.equals(used)).sorted().limit(3).toList();
            }
        } catch (IOException | RuntimeException e) {
            return List.of();
        }
    }
}
