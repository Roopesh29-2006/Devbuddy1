package com.proofix.agent.chats;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.proofix.runner.angio.Measurement;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Saved chats: one JSON file per chat, {@code <DevBuddy data folder>/chats/<id>.json}
 * ({@code %LOCALAPPDATA%\DevBuddy\chats} on Windows), next to the angiogram's data and never
 * inside a git working tree. Each file is replaced atomically after every entry.
 *
 * <p>Format (schemaVersion 1): {@code id}, {@code startedAt}, {@code model}, {@code graphName}
 * (file name only), {@code budget} {@code {testsUsed, secondsUsed}}, optional {@code target}
 * {@code {p95Ms, source}} (absent: the default target) and {@code entries}: {@code user},
 * {@code agent}, {@code tool_call}, {@code tool_result}, {@code approval}, {@code report},
 * {@code notice}, {@code target}, {@code check}, each with {@code at}. Never stored: the API key, absolute paths, the base URL,
 * host names (every string passes {@link Redact}).
 */
public final class ChatStore {

    public static final int SCHEMA_VERSION = 1;
    public static final Pattern ID = Pattern.compile("\\d{8}-\\d{6}-[0-9a-f]{4}");
    static final long MAX_FILE_BYTES = com.proofix.agent.Thresholds.MAX_CHAT_FILE_BYTES;
    private static final DateTimeFormatter ID_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    public static final class StoreException extends Exception {
        public StoreException(String message) {
            super(message);
        }
    }

    private final Path dir;
    private final Clock clock;

    /** {@code dataRoot}: the DevBuddy data folder; chats go into its {@code chats} folder. */
    public ChatStore(Path dataRoot, Clock clock) throws StoreException {
        this.dir = dataRoot.toAbsolutePath().normalize().resolve("chats");
        this.clock = clock;
        for (Path p = dir; p != null; p = p.getParent()) {
            if (Files.exists(p.resolve(".git"), LinkOption.NOFOLLOW_LINKS)) {
                throw new StoreException("the chats folder would be inside a git working tree; set the DevBuddy data folder elsewhere");
            }
        }
    }

    /** One chat in memory; {@link #save()} writes it. */
    public final class Chat {
        private final Map<String, Object> doc;
        private final Redact redact;

        private Chat(Map<String, Object> doc, Redact redact) {
            this.doc = doc;
            this.redact = redact;
        }

        public String id() {
            return (String) doc.get("id");
        }

        @SuppressWarnings("unchecked")
        public List<Map<String, Object>> entries() {
            return (List<Map<String, Object>>) doc.get("entries");
        }

        public int testsUsed() {
            return ((Number) budget().get("testsUsed")).intValue();
        }

        public Duration timeUsed() {
            return Duration.ofMillis(Math.round(((Number) budget().get("secondsUsed")).doubleValue() * 1000));
        }

        @SuppressWarnings("unchecked")
        private Map<String, Object> budget() {
            return (Map<String, Object>) doc.get("budget");
        }

        /** The saved response-time target, or null (the default applies). */
        public Integer targetP95Ms() {
            return doc.get("target") instanceof Map<?, ?> t && t.get("p95Ms") instanceof Number n ? n.intValue() : null;
        }

        /** Saves the target ({@code source}: option or chat). */
        public void target(int p95Ms, String source) throws StoreException {
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("p95Ms", p95Ms);
            t.put("source", source);
            doc.put("target", t);
            save();
        }

        public void budget(int testsUsed, Duration timeUsed) throws StoreException {
            budget().put("testsUsed", testsUsed);
            budget().put("secondsUsed", timeUsed.toMillis() / 1000.0);
            save();
        }

        /** Adds an entry ({@code type} + fields, redacted) and saves. */
        public void add(String type, Map<String, Object> fields) throws StoreException {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("type", type);
            e.put("at", clock.instant().toString());
            Object clean = redact.value(fields);
            if (clean instanceof Map<?, ?> m) {
                for (Map.Entry<?, ?> x : m.entrySet()) e.put((String) x.getKey(), x.getValue());
            }
            if (RESULTS.contains(type)) e.put(com.proofix.agent.app.FullSpeed.FIELD, com.proofix.agent.app.FullSpeed.status());
            entries().add(e);
            save();
        }

        /** Entries that hold measured times. */
        private static final java.util.Set<String> RESULTS = java.util.Set.of("tool_result", "report", "fallback");

        public void save() throws StoreException {
            try {
                Files.createDirectories(dir);
                Measurement.writeAtomically(dir.resolve(id() + ".json"), JSON.writeValueAsBytes(doc));
            } catch (IOException e) {
                throw new StoreException("the chat could not be saved");
            }
        }
    }

    /** A new chat; {@code secret} (the API key value, or null) is never written. */
    public Chat create(String model, String graphName, String secret) throws StoreException {
        byte[] r = new byte[2];
        RANDOM.nextBytes(r);
        String id = ID_TIME.format(clock.instant().atZone(ZoneId.systemDefault())) + "-" + HexFormat.of().formatHex(r);
        Redact redact = new Redact(secret);
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("schemaVersion", SCHEMA_VERSION);
        doc.put("id", id);
        doc.put("startedAt", clock.instant().toString());
        doc.put("model", redact.text(model));
        doc.put("graphName", redact.text(graphName));
        Map<String, Object> budget = new LinkedHashMap<>();
        budget.put("testsUsed", 0);
        budget.put("secondsUsed", 0.0);
        doc.put("budget", budget);
        doc.put("entries", new ArrayList<Map<String, Object>>());
        Chat c = new Chat(doc, redact);
        c.save();
        return c;
    }

    @SuppressWarnings("unchecked")
    public Chat load(String id, String secret) throws StoreException {
        if (!ID.matcher(id).matches()) throw new StoreException("not a chat id: " + id);
        Path f = dir.resolve(id + ".json");
        try {
            if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) throw new StoreException("no saved chat " + id + " (see chat --list)");
            if (Files.size(f) > MAX_FILE_BYTES) throw new StoreException("chat " + id + " is too large to open");
            Map<String, Object> doc = JSON.readValue(f.toFile(), LinkedHashMap.class);
            if (!Integer.valueOf(SCHEMA_VERSION).equals(doc.get("schemaVersion")) || !id.equals(doc.get("id"))
                    || !(doc.get("entries") instanceof List) || !(doc.get("budget") instanceof Map)) {
                throw new StoreException("chat " + id + " is not a DevBuddy chat this version can open");
            }
            return new Chat(doc, new Redact(secret));
        } catch (IOException e) {
            throw new StoreException("chat " + id + " could not be read");
        }
    }

    /** One line per saved chat, oldest first: id, start, tests, first question. */
    public record Summary(String id, String startedAt, int tests, String firstQuestion) {}

    public List<Summary> list() {
        List<Summary> out = new ArrayList<>();
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return out;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(dir, "*.json")) {
            for (Path f : files) {
                String name = f.getFileName().toString();
                String id = name.substring(0, name.length() - 5);
                if (!ID.matcher(id).matches()) continue;
                try {
                    Chat c = load(id, null);
                    String first = null;
                    for (Map<String, Object> e : c.entries()) {
                        if ("user".equals(e.get("type"))) {
                            first = (String) e.get("text");
                            break;
                        }
                    }
                    out.add(new Summary(id, (String) c.doc.get("startedAt"), c.testsUsed(), first));
                } catch (StoreException ignored) {
                    // a damaged file is skipped, never shown
                }
            }
        } catch (IOException e) {
            return out;
        }
        out.sort(java.util.Comparator.comparing(Summary::id));
        return out;
    }

    public Path dir() {
        return dir;
    }
}
