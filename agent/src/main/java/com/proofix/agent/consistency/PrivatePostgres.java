package com.proofix.agent.consistency;

import com.proofix.agent.app.AppEnv;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * A PostgreSQL server of DevBuddy's own for one safe copy: the installed programs with a new, empty data folder, on a free
 * port of 127.0.0.1, with random names and passwords. The person's own server and its databases are never contacted.
 * {@link #close} stops it and deletes the folder.
 *
 * <p>[SEC] The app gets an ordinary user, which can't start programs, read files or make other databases. The passwords are
 * only in this object, in the environment of the copy, and hashed in the folder.
 */
public final class PrivatePostgres implements AutoCloseable {

    /** Why there is no server; safe to show. */
    public static final class Unavailable extends Exception {
        Unavailable(String why) {
            super(why);
        }
    }

    private static final boolean WINDOWS = File.separatorChar == '\\';
    private static final String HOST = "127.0.0.1";
    private static final int TRIES = 3;
    private static final int LIMIT_S = 90;
    private static final String NOT_INSTALLED = "PostgreSQL is not installed here (initdb and pg_ctl were not found). DevBuddy needs its programs, not your server";
    /** Speed only: nobody needs this data after a power cut. Nothing the app sends is written to the server's log. */
    private static final String CONFIG = """

            listen_addresses = '127.0.0.1'
            unix_socket_directories = ''
            fsync = off
            full_page_writes = off
            log_statement = 'none'
            log_min_messages = fatal
            log_min_error_statement = panic
            """;

    private final Path bin;
    private final Path folder;
    private final int port;
    private final String admin = "devbuddy_" + random(4);
    private final String adminPassword = random(24);
    private final String name = "copy_" + random(4);
    private final String user = "app_" + random(4);
    private final String password = random(24);
    private boolean closed;

    private PrivatePostgres(Path bin, Path folder, int port) {
        this.bin = bin;
        this.folder = folder;
        this.port = port;
    }

    /** Starts a server in a new folder under {@code all}, which holds nothing else but such folders. */
    public static PrivatePostgres start(Path all) throws Unavailable {
        Path bin = programs();
        if (bin == null) throw new Unavailable(NOT_INSTALLED);
        sweep(bin, all);
        for (int i = 1; ; i++) {
            PrivatePostgres p = null;
            try {
                p = new PrivatePostgres(bin, all.resolve("pg-" + random(4)), freePort());
                p.start();
                return p;
            } catch (IOException | SQLException e) {
                if (p != null) p.close();
                if (i == TRIES) throw new Unavailable("a private PostgreSQL server could not be started (" + e.getMessage() + ")");
            }
        }
    }

    private void start() throws IOException, SQLException {
        Files.createDirectories(folder);
        ProcessHandle me = ProcessHandle.current();
        Files.writeString(folder.resolve("owner"), me.pid() + " " + started(me));
        Path secret = folder.resolve("first");
        Files.writeString(secret, adminPassword);
        try {
            if (!run(bin, "initdb", "-D", data(folder).toString(), "-U", admin, "--pwfile=" + secret, "--auth=scram-sha-256", "--encoding=UTF8", "--no-locale", "--no-sync")) {
                throw new IOException("initdb failed");
            }
        } finally {
            Files.deleteIfExists(secret);
        }
        Files.writeString(data(folder).resolve("postgresql.conf"), CONFIG + "port = " + port + "\n", java.nio.file.StandardOpenOption.APPEND);
        if (!run(bin, "pg_ctl", "start", "-w", "-t", "60", "-D", data(folder).toString(), "-l", folder.resolve("server.log").toString())) throw new IOException("pg_ctl start failed");
        try (Connection c = connect("postgres"); Statement s = c.createStatement()) {
            s.execute("CREATE ROLE " + user + " LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION PASSWORD '" + password + "'");
            s.execute("CREATE DATABASE " + name + " OWNER " + user);
        }
    }

    private Connection connect(String database) throws SQLException {
        Properties p = new Properties();
        p.setProperty("user", admin);
        p.setProperty("password", adminPassword);
        p.setProperty("connectTimeout", "10");
        p.setProperty("sslmode", "disable");
        Connection c = new org.postgresql.Driver().connect("jdbc:postgresql://" + HOST + ":" + port + "/" + database, p);
        if (c == null) throw new SQLException("no driver");
        return c;
    }

    /** A connection to the copy's database, as its administrator: for DevBuddy only, never for the app. */
    Connection admin() throws SQLException {
        return connect(name);
    }

    public int port() {
        return port;
    }

    /** The values of {@code env} with this server's address and the app's user filled in. */
    public Map<String, String> fill(Map<String, String> env) {
        Map<String, String> out = new HashMap<>();
        env.forEach((k, v) -> out.put(k, v.replace("{host}", HOST).replace("{port}", String.valueOf(port)).replace("{name}", name).replace("{user}", user)
                .replace("{password}", password).replace("{url}", "postgresql://" + user + ":" + password + "@" + HOST + ":" + port + "/" + name)));
        return out;
    }

    /** {@code text} without the app's password. */
    public String clean(String text) {
        return text.replace(password, "***").replace(adminPassword, "***");
    }

    /** Whether the app's commands made any table. */
    public boolean hasTables() throws SQLException {
        try (Connection c = admin()) {
            return !PostgresReset.tables(c).isEmpty();
        }
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        remove(bin, folder);
    }

    public Path folder() {
        return folder;
    }

    private static Path data(Path folder) {
        return folder.resolve("data");
    }

    private static void remove(Path bin, Path folder) {
        Path running = data(folder).resolve("postmaster.pid");
        if (Files.exists(running)) try {
            long pid = Long.parseLong(Files.readAllLines(running).get(0).strip());
            if (!run(bin, "pg_ctl", "stop", "-m", "immediate", "-w", "-t", "30", "-D", data(folder).toString())) {
                ProcessHandle.of(pid).filter(p -> p.info().command().map(x -> x.contains("postgres")).orElse(false)).ifPresent(ProcessHandle::destroyForcibly);
            }
        } catch (IOException | RuntimeException e) {
            // it ended by itself
        }
        for (int i = 0; i < 25 && Files.exists(folder); i++) { // Windows: a program that just ended may still hold a file
            try (Stream<Path> all = Files.walk(folder)) {
                for (Path f : all.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(f);
            } catch (IOException | java.io.UncheckedIOException e) {
                try {
                    Thread.sleep(200);
                } catch (InterruptedException x) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    /** Servers of a DevBuddy that was killed and could not stop them. */
    private static void sweep(Path bin, Path all) {
        if (!Files.isDirectory(all)) return;
        try (Stream<Path> list = Files.list(all)) {
            for (Path f : list.filter(x -> x.getFileName().toString().matches("pg-[0-9a-f]{8}")).toList()) {
                Path owner = f.resolve("owner");
                if (!Files.isRegularFile(owner)) continue; // being made, or being deleted
                String[] w = Files.readString(owner).split(" ");
                boolean alive = w.length == 2 && ProcessHandle.of(Long.parseLong(w[0])).filter(p -> started(p).equals(w[1])).isPresent();
                if (!alive) remove(bin, f);
            }
        } catch (IOException | RuntimeException e) {
            // next time
        }
    }

    private static String started(ProcessHandle p) {
        return p.info().startInstant().map(t -> String.valueOf(t.toEpochMilli())).orElse("0");
    }

    /** The folder with initdb and pg_ctl: on the PATH, else the newest where installers put it. */
    private static Path programs() {
        List<Path> places = new ArrayList<>();
        String path = System.getenv("PATH");
        if (path != null) for (String p : path.split(File.pathSeparator)) {
            try {
                if (!p.isBlank() && Path.of(p).isAbsolute()) places.add(Path.of(p));
            } catch (java.nio.file.InvalidPathException e) {
                // not a folder
            }
        }
        for (String s : WINDOWS ? List.of("C:/Program Files/PostgreSQL") : List.of("/usr/lib/postgresql", "/opt/homebrew/opt", "/usr/local/opt")) {
            if (Files.isDirectory(Path.of(s))) try (Stream<Path> l = Files.list(Path.of(s))) {
                l.filter(p -> p.getFileName().toString().matches("(postgresql@)?\\d+")).sorted(Comparator.comparingInt((Path p) -> -Integer.parseInt(p.getFileName().toString().replaceAll("\\D", ""))))
                        .forEach(p -> places.add(p.resolve("bin")));
            } catch (IOException e) {
                // not there
            }
        }
        String end = WINDOWS ? ".exe" : "";
        for (Path p : places) if (Files.isRegularFile(p.resolve("initdb" + end)) && Files.isRegularFile(p.resolve("pg_ctl" + end))) return p;
        return null;
    }

    private static boolean run(Path bin, String program, String... words) throws IOException {
        List<String> line = new ArrayList<>(List.of(bin.resolve(program + (WINDOWS ? ".exe" : "")).toString()));
        line.addAll(List.of(words));
        ProcessBuilder b = new ProcessBuilder(line).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD);
        Map<String, String> env = AppEnv.forApp(System.getenv(), Map.of());
        env.keySet().removeIf(k -> k.toUpperCase(java.util.Locale.ROOT).startsWith("PG")); // the person's own server
        b.environment().clear();
        b.environment().putAll(env);
        Process p = b.start();
        try {
            if (p.waitFor(LIMIT_S, TimeUnit.SECONDS)) return p.exitValue() == 0;
            p.destroyForcibly();
            throw new IOException(program + " took too long");
        } catch (InterruptedException e) {
            p.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("stopped");
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getByName(HOST))) {
            return s.getLocalPort();
        }
    }

    private static String random(int bytes) {
        byte[] b = new byte[bytes];
        new SecureRandom().nextBytes(b);
        return HexFormat.of().formatHex(b);
    }
}
