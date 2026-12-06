package com.proofix.runner.angio;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * What the app under test was started with, read from the live folder so a run's summary states
 * the real sample ratio and pool size:
 * <ul>
 *   <li>{@code agent-settings.json}, written by {@code angio aim}: {@code {sampleRatio}} of the
 *   agent config it wrote.</li>
 *   <li>{@code app-start.json}, written by {@code tools/angio/start-demo.ps1} just before it
 *   starts the app and deleted when the app exits: {@code {db, sampleRatio, poolSizeOverride,
 *   poolEnvOverride}}.</li>
 * </ul>
 * The sample ratio comes from {@code app-start.json} (what the running app got), else from
 * {@code agent-settings.json}, else the default 0.02 marked as assumed. The pool size is known only
 * when the start script overrode it; "not overridden at start" when the script started the app
 * without an override (the code's own config applies); otherwise "unknown". Nothing else from
 * these files is used, and bad values are ignored with a warning, never guessed.
 */
public final class LiveSettings {
    private LiveSettings() {}

    public static final String AGENT_SETTINGS = "agent-settings.json";
    public static final String APP_START = "app-start.json";
    public static final long MAX_BYTES = 64 * 1024;
    public static final int MAX_POOL = 200;

    public static final String POOL_OVERRIDE = "start-script override";
    public static final String POOL_NOT_OVERRIDDEN = "not overridden at start";
    public static final String POOL_UNKNOWN = "unknown";

    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * @param sampleSource "start-script", "aim" or "assumed default"
     * @param poolSize     the size the app's pool was set to at start, or null when not known
     * @param poolSizeSource {@link #POOL_OVERRIDE}, {@link #POOL_NOT_OVERRIDDEN} or {@link #POOL_UNKNOWN}
     * @param db           "h2"/"postgres" from the start script, or null
     */
    public record Runtime(double sampleRatio, String sampleSource, Long poolSize, String poolSizeSource, String db,
                          List<String> warnings) {
        public Runtime {
            warnings = List.copyOf(warnings);
        }
    }

    /** {@code {"schemaVersion":1,"sampleRatio":r}}, the content of {@link #AGENT_SETTINGS}. */
    public static String agentSettingsJson(double ratio) {
        return "{\"schemaVersion\":1,\"sampleRatio\":" + ratio + "}\n";
    }

    public static Runtime read(Path live) {
        List<String> warnings = new ArrayList<>();
        JsonNode start = json(live.resolve(APP_START), warnings);
        JsonNode aim = json(live.resolve(AGENT_SETTINGS), warnings);
        Double startRatio = ratio(start, APP_START, warnings);
        Double aimRatio = ratio(aim, AGENT_SETTINGS, warnings);
        double ratio;
        String source;
        if (startRatio != null) {
            ratio = startRatio;
            source = "start-script";
            if (aimRatio != null && !aimRatio.equals(startRatio)) {
                warnings.add("the app was started with sample ratio " + startRatio + " but aim has since written "
                        + aimRatio + "; using " + startRatio + " (what the running app uses)");
            }
        } else if (aimRatio != null) {
            ratio = aimRatio;
            source = "aim";
        } else {
            ratio = AgentConfig.SAMPLE_RATIO;
            source = "assumed default";
        }
        Long pool = null;
        String poolSource = POOL_UNKNOWN;
        String db = null;
        if (start != null) {
            JsonNode d = start.path("db");
            if (d.isTextual() && (d.asText().equals("h2") || d.asText().equals("postgres"))) db = d.asText();
            JsonNode o = start.path("poolSizeOverride");
            boolean envOverride = start.path("poolEnvOverride").asBoolean(true);
            if (o.isIntegralNumber() && o.asLong() >= 1 && o.asLong() <= MAX_POOL) {
                pool = o.asLong();
                poolSource = POOL_OVERRIDE;
            } else if (o.isNull() && !envOverride) {
                poolSource = POOL_NOT_OVERRIDDEN;
            } else if (!o.isNull() && !o.isMissingNode()) {
                warnings.add(APP_START + " has an invalid poolSizeOverride; pool size unknown");
            }
        }
        return new Runtime(ratio, source, pool, poolSource, db, warnings);
    }

    private static Double ratio(JsonNode n, String file, List<String> warnings) {
        if (n == null) return null;
        JsonNode r = n.path("sampleRatio");
        if (r.isNumber() && r.asDouble() >= AgentConfig.MIN_SAMPLE && r.asDouble() <= AgentConfig.MAX_SAMPLE) return r.asDouble();
        warnings.add(file + " has no valid sampleRatio; ignored");
        return null;
    }

    private static JsonNode json(Path f, List<String> warnings) {
        try {
            if (Files.isSymbolicLink(f) || !Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) return null;
            if (Files.size(f) > MAX_BYTES) {
                warnings.add(f.getFileName() + " is too large; ignored");
                return null;
            }
            // Windows PowerShell 5.1 may write a byte-order mark; Jackson reads UTF-8 with one fine.
            JsonNode n = JSON.readTree(f.toFile());
            if (n == null || !n.isObject()) {
                warnings.add(f.getFileName() + " is not a JSON object; ignored");
                return null;
            }
            return n;
        } catch (IOException e) {
            warnings.add(f.getFileName().toString().toLowerCase(Locale.ROOT) + " could not be read; ignored");
            return null;
        }
    }
}
