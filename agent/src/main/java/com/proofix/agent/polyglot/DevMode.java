package com.proofix.agent.polyglot;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Start commands for developing: they reload pages and code all the time, or serve few requests at once, so the app is far
 * slower than in production. A check of such an app says little about real traffic, and DevBuddy says so.
 */
public final class DevMode {
    private DevMode() {}

    private record Kind(Pattern command, String instead) {}

    private static final List<Kind> KINDS = List.of(
            new Kind(Pattern.compile("(?:^|[\\\\/\\s])gradlew?(?:\\.bat)?\\s(?:.*\\s)?:?(?:[\\w-]+:)*bootrun(?:\\s|$)"),
                    "Build it with \"gradlew bootJar\", then start it with \"java -jar build/libs/<the app>.jar\""),
            new Kind(Pattern.compile("(?:^|\\s)spring-boot:run(?:\\s|$)"),
                    "Build it with \"mvnw -DskipTests package\", then start it with \"java -jar target/<the app>.jar\""),
            new Kind(Pattern.compile("(?:^|[\\\\/\\s])manage\\.py\\s(?:.*\\s)?runserver(?:\\s|$)"), "Start it with a production server such as waitress or gunicorn"),
            new Kind(Pattern.compile("(?:^|[\\\\/\\s])flask(?:\\.exe)?\\s(?:.*\\s)?run(?:\\s|$)"), "Start it with a production server such as waitress or gunicorn"),
            new Kind(Pattern.compile("(?:^|[\\\\/\\s])(?:npm|pnpm|yarn|bun)(?:\\.cmd)?\\s(?:run\\s)?(?:dev|start:dev|develop)(?:\\s|$)|(?:^|[\\\\/\\s])(?:next|nuxt)(?:\\.cmd)?\\sdev(?:\\s|$)"
                    + "|(?:^|[\\\\/\\s])nodemon(?:\\.cmd)?\\s"), "Start it the way it runs in production, often \"npm run build\" and then \"npm start\""));

    /** What to use instead; null when the command isn't known to be one for developing. */
    public static String instead(String command) {
        if (command == null) return null;
        String c = command.toLowerCase(Locale.ROOT);
        return KINDS.stream().filter(k -> k.command().matcher(c).find()).map(Kind::instead).findFirst().orElse(null);
    }

    /** One line for the person, or null. */
    public static String note(String command) {
        String instead = instead(command);
        return instead == null ? null : "Your app runs in development mode, which can be many times slower than production, so these times say little about real traffic. "
                + instead + ", and check again.";
    }
}
