package com.proofix.agent.consistency;

import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteConnection;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * Puts the SQLite databases of a safe copy back to one moment, while the app keeps running: SQLite's own backup writes the
 * saved pages back under SQLite's locks, so the app's open connections see the change. Everything in the database comes
 * back, login sessions too. What the app keeps in its memory, its cache or its files does not.
 *
 * <p>Only for files inside the copy: {@link #take} refuses any other. The saved files hold the app's data; {@link #close}
 * deletes them.
 */
public final class DatabaseReset implements AutoCloseable {

    /** How long a request that is still working may hold the database. */
    private static final int WAIT_MS = 5_000;
    private static final int STEP_MS = 20;
    private static final int PAGES = 10_000;

    /** Why the databases could not be saved or put back; safe to show (no values, no SQL). */
    public static final class ResetFailed extends Exception {
        ResetFailed(String why) {
            super(why);
        }
    }

    private record Saved(Path database, Path file) {}

    private final List<Saved> all;

    private DatabaseReset(List<Saved> all) {
        this.all = List.copyOf(all);
    }

    /** Saves {@code databases}, all inside {@code copy}, into the new folder {@code into}. The app may be running. */
    public static DatabaseReset take(Path copy, List<Path> databases, Path into) throws ResetFailed {
        if (databases.isEmpty()) throw new ResetFailed("there is no database to save");
        List<Saved> saved = new ArrayList<>();
        DatabaseReset reset = null;
        try {
            Path top = copy.toRealPath();
            for (Path d : databases) {
                if (!d.toRealPath().startsWith(top)) throw new ResetFailed("a database is outside the safe copy, so it is never touched");
            }
            Files.createDirectories(into);
            for (Path d : databases) saved.add(new Saved(d.toRealPath(), into.resolve("state-" + saved.size() + ".db")));
            reset = new DatabaseReset(saved);
            for (Saved s : reset.all) {
                Files.deleteIfExists(s.file());
                try (SQLiteConnection from = open(s.database(), false)) {
                    done(from.getDatabase().backup("main", s.file().toString(), null, STEP_MS, WAIT_MS / STEP_MS, PAGES), "saved");
                }
            }
            return reset;
        } catch (IOException | SQLException e) {
            if (reset != null) reset.close();
            throw new ResetFailed("the copy's database could not be saved" + locked(e));
        } catch (ResetFailed e) {
            if (reset != null) reset.close();
            throw e;
        }
    }

    /** Puts every database back. No request may be running; one that still holds the database makes this fail, never half done. */
    public void reset() throws ResetFailed {
        for (Saved s : all) {
            if (!Files.isRegularFile(s.database())) throw new ResetFailed("the copy's database is gone");
            try (SQLiteConnection to = open(s.database(), false)) {
                done(to.getDatabase().restore("main", s.file().toString(), null, STEP_MS, WAIT_MS / STEP_MS, PAGES), "put back");
                boolean wal;
                try (Statement q = to.createStatement(); ResultSet r = q.executeQuery("PRAGMA journal_mode")) {
                    wal = r.next() && r.getString(1).equalsIgnoreCase("wal");
                }
                // with a write-ahead log a reader doesn't stop the reset, but would go on seeing the old data
                if (wal) try (Statement q = to.createStatement(); ResultSet r = q.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)")) {
                    if (!r.next() || r.getInt(1) != 0) throw new ResetFailed("the app still reads the old state of its database");
                }
            } catch (SQLException e) {
                throw new ResetFailed("the copy's database could not be put back" + locked(e));
            }
        }
    }

    /** Whether every database holds exactly the saved rows now. */
    public boolean unchanged() throws ResetFailed {
        for (Saved s : all) if (!fingerprint(s.database()).equals(fingerprint(s.file()))) return false;
        return true;
    }

    private static void done(int code, String what) throws ResetFailed {
        if (code != 0) {
            throw new ResetFailed("the copy's database could not be " + what + ((code & 0xff) == 5 || (code & 0xff) == 6
                    ? ": the app still uses it after " + WAIT_MS / 1000 + " s" : " (SQLite error " + code + ")"));
        }
    }

    private static String locked(Exception e) {
        return e instanceof SQLException s && ((s.getErrorCode() & 0xff) == 5 || (s.getErrorCode() & 0xff) == 6)
                ? ": the app still uses it after " + WAIT_MS / 1000 + " s" : " (" + e.getClass().getSimpleName() + ")";
    }

    private static SQLiteConnection open(Path file, boolean readOnly) throws SQLException {
        SQLiteConfig c = new SQLiteConfig();
        c.setBusyTimeout(WAIT_MS);
        c.setReadOnly(readOnly);
        if (!Files.isRegularFile(file)) throw new SQLException("no such file");
        return (SQLiteConnection) c.createConnection("jdbc:sqlite:" + file);
    }

    /** A connection that can only read. */
    static Connection reader(Path database) throws SQLException {
        return open(database, true);
    }

    /** Whether SQLite finds this copied file whole: it may have been copied while the app was writing. */
    public static boolean whole(Path database) {
        try (Connection c = open(database, false); Statement s = c.createStatement(); ResultSet r = s.executeQuery("PRAGMA quick_check(1)")) {
            return r.next() && "ok".equals(r.getString(1));
        } catch (SQLException e) {
            return false;
        }
    }

    /** One number for all rows of all tables: equal only when the content is the same. Never the content itself. */
    static String fingerprint(Path database) throws ResetFailed {
        try (Connection c = open(database, true); Statement s = c.createStatement()) {
            MessageDigest sum = MessageDigest.getInstance("SHA-256");
            List<String> tables = new ArrayList<>();
            try (ResultSet r = s.executeQuery("SELECT type, name, sql FROM sqlite_master ORDER BY type, name")) {
                while (r.next()) {
                    String sql = r.getString(3);
                    add(sum, r.getString(1), r.getString(2), sql);
                    // a virtual table's rows are in ordinary tables beside it, which are read too
                    if (r.getString(1).equals("table") && !String.valueOf(sql).regionMatches(true, 0, "CREATE VIRTUAL", 0, 14)) tables.add(r.getString(2));
                }
            }
            for (String t : tables) {
                add(sum, "table", t);
                try (ResultSet r = s.executeQuery("SELECT * FROM \"" + t.replace("\"", "\"\"") + "\"")) {
                    int columns = r.getMetaData().getColumnCount();
                    while (r.next()) for (int i = 1; i <= columns; i++) add(sum, r.getObject(i));
                }
            }
            return HexFormat.of().formatHex(sum.digest());
        } catch (SQLException | NoSuchAlgorithmException e) {
            throw new ResetFailed("the copy's database could not be read" + locked(e));
        }
    }

    private static void add(MessageDigest sum, Object... values) {
        for (Object v : values) {
            byte[] b = v == null ? new byte[0] : v instanceof byte[] raw ? raw : v.toString().getBytes(StandardCharsets.UTF_8);
            sum.update(((v == null ? "null" : v.getClass().getSimpleName()) + ":" + b.length + ":").getBytes(StandardCharsets.UTF_8));
            sum.update(b);
        }
    }

    /** Deletes the saved files. */
    @Override
    public void close() {
        for (Saved s : all) {
            try {
                Files.deleteIfExists(s.file());
            } catch (IOException e) {
                // it is inside the copy, which is deleted next
            }
        }
    }
}
