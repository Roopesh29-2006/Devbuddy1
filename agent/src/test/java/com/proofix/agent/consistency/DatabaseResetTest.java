package com.proofix.agent.consistency;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The database of a safe copy goes back to one moment while the app has it open. {@code app} is the app's own connection. */
class DatabaseResetTest {

    @TempDir
    Path dir;

    private Path database(String mode) throws SQLException {
        Path f = dir.resolve("copy/app.db");
        f.getParent().toFile().mkdirs();
        try (Connection c = connect(f)) {
            run(c, "PRAGMA journal_mode=" + mode);
            run(c, "CREATE TABLE item(id INTEGER PRIMARY KEY AUTOINCREMENT, stock INTEGER, picture BLOB)");
            run(c, "CREATE TABLE session(token TEXT PRIMARY KEY, who TEXT)");
            run(c, "INSERT INTO item(stock, picture) VALUES (10, x'00ff'), (NULL, NULL)");
            run(c, "INSERT INTO session VALUES ('canary-a', 'first'), ('canary-b', 'second')");
        }
        return f;
    }

    private static Connection connect(Path f) throws SQLException {
        return DriverManager.getConnection("jdbc:sqlite:" + f);
    }

    private static void run(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static int number(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
            assertTrue(r.next());
            return r.getInt(1);
        }
    }

    private DatabaseReset take(Path f) throws Exception {
        return DatabaseReset.take(dir.resolve("copy"), List.of(f), dir.resolve("copy/state"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"DELETE", "WAL"})
    void everythingComesBackForTheAppsOpenConnection(String mode) throws Exception {
        Path f = database(mode);
        try (Connection app = connect(f); DatabaseReset reset = take(f)) {
            assertTrue(reset.unchanged());
            for (int i = 0; i < 20; i++) {
                run(app, "UPDATE item SET stock = stock - 1 WHERE id = 1");
                run(app, "INSERT INTO item(stock) VALUES (5)");
                run(app, "DELETE FROM session");
                run(app, "CREATE TABLE extra(x)");
                assertFalse(reset.unchanged());
                reset.reset();
                assertTrue(reset.unchanged(), "round " + i);
                assertEquals(10, number(app, "SELECT stock FROM item WHERE id = 1"));
                assertEquals(2, number(app, "SELECT count(*) FROM session"), "both logins are still there");
                assertEquals(2, number(app, "SELECT seq FROM sqlite_sequence WHERE name = 'item'"), "the next number is the same again");
                assertEquals(0, number(app, "SELECT count(*) FROM sqlite_master WHERE name = 'extra'"));
            }
        }
        assertFalse(Files.exists(dir.resolve("copy/state/state-0.db")), "the saved data is deleted");
    }

    @Test
    void anUnfinishedWriteMakesTheResetFailAndChangesNothing() throws Exception {
        Path f = database("DELETE");
        try (Connection app = connect(f); DatabaseReset reset = take(f)) {
            run(app, "UPDATE item SET stock = 3 WHERE id = 1");
            run(app, "BEGIN IMMEDIATE");
            run(app, "UPDATE item SET stock = 2 WHERE id = 1");
            DatabaseReset.ResetFailed e = assertThrows(DatabaseReset.ResetFailed.class, reset::reset);
            assertTrue(e.getMessage().contains("still uses it"), e.getMessage());
            run(app, "COMMIT");
            assertEquals(2, number(app, "SELECT stock FROM item WHERE id = 1"), "not half put back");
            reset.reset();
            assertEquals(10, number(app, "SELECT stock FROM item WHERE id = 1"));
        }
    }

    /** A write-ahead log lets the reset through while a request still reads: it would go on seeing the old rows. */
    @Test
    void aReaderOfTheOldStateMakesTheResetFail() throws Exception {
        Path f = database("WAL");
        try (Connection app = connect(f); Connection writer = connect(f); DatabaseReset reset = take(f)) {
            run(writer, "UPDATE item SET stock = 3 WHERE id = 1");
            run(app, "BEGIN");
            assertEquals(3, number(app, "SELECT stock FROM item WHERE id = 1"));
            assertThrows(DatabaseReset.ResetFailed.class, reset::reset);
            run(app, "COMMIT");
            reset.reset();
            assertEquals(10, number(app, "SELECT stock FROM item WHERE id = 1"));
        }
    }

    @Test
    void aDatabaseOutsideTheCopyIsNeverTouched() throws Exception {
        Path f = database("DELETE");
        Path real = Files.copy(f, dir.resolve("real.db"));
        byte[] before = Files.readAllBytes(real);
        assertThrows(DatabaseReset.ResetFailed.class, () -> DatabaseReset.take(dir.resolve("copy"), List.of(f, real), dir.resolve("copy/state")));
        assertThrows(DatabaseReset.ResetFailed.class, () -> take(dir.resolve("copy/../real.db")));
        assertThrows(DatabaseReset.ResetFailed.class, () -> DatabaseReset.take(dir.resolve("copy"), List.of(), dir.resolve("copy/state")));
        org.junit.jupiter.api.Assertions.assertArrayEquals(before, Files.readAllBytes(real));
    }

    @Test
    void aHalfCopiedDatabaseIsNoticed() throws Exception {
        Path f = database("DELETE");
        assertTrue(DatabaseReset.whole(f));
        byte[] all = Files.readAllBytes(f);
        Files.write(f, java.util.Arrays.copyOf(all, all.length - 5000));
        assertFalse(DatabaseReset.whole(f));
    }
}
