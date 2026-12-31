package com.proofix.agent.consistency;

import com.proofix.agent.consistency.DatabaseReset.ResetFailed;
import com.proofix.agent.consistency.PostgresReset.Proof;
import com.proofix.agent.consistency.PostgresReset.State;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** A real private server. Skipped where PostgreSQL is not installed; the installed server itself is never used. */
class PostgresResetTest {

    @TempDir
    static Path dir;
    private static PrivatePostgres server;

    @BeforeAll
    static void start() throws Exception {
        try {
            server = PrivatePostgres.start(dir.resolve("postgres"));
        } catch (PrivatePostgres.Unavailable e) {
            assumeTrue(!e.getMessage().contains("not installed"), e.getMessage());
            throw e;
        }
    }

    @AfterAll
    static void stop() throws Exception {
        if (server == null) return;
        server.close();
        assertFalse(Files.exists(server.folder()), "the server's folder is deleted");
        assertThrows(SQLException.class, PostgresResetTest::app);
    }

    /** Connected as the app is. */
    private static Connection app() throws SQLException {
        Map<String, String> at = server.fill(Map.of("u", "jdbc:postgresql://{host}:{port}/{name}", "user", "{user}", "password", "{password}"));
        Properties p = new Properties();
        p.setProperty("user", at.get("user"));
        p.setProperty("password", at.get("password"));
        return new org.postgresql.Driver().connect(at.get("u"), p);
    }

    private static void run(Connection c, String... sql) throws SQLException {
        try (Statement s = c.createStatement()) {
            for (String q : sql) s.execute(q);
        }
    }

    private static String one(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
            r.next();
            return r.getString(1);
        }
    }

    @BeforeEach
    void tables() throws Exception {
        try (Connection c = app()) {
            run(c, "DROP SCHEMA public CASCADE", "CREATE SCHEMA public",
                    "CREATE TABLE stock (id serial PRIMARY KEY, have int, twice int GENERATED ALWAYS AS (have * 2) STORED, best int)",
                    "CREATE TABLE sale (id int GENERATED ALWAYS AS IDENTITY PRIMARY KEY, stock int REFERENCES stock, price numeric(8,2), at timestamptz DEFAULT now(), rate float8, raw bytea, more jsonb)",
                    "ALTER TABLE stock ADD FOREIGN KEY (best) REFERENCES sale DEFERRABLE INITIALLY DEFERRED", // round in a circle
                    "CREATE TABLE \"Odd \"\"name\" (t text, \"select\" text)", // no key, and the same row twice
                    "CREATE SEQUENCE number START 100", "CREATE SEQUENCE ahead CACHE 20",
                    "CREATE TABLE log (what text)",
                    "CREATE FUNCTION note() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN INSERT INTO log VALUES (TG_OP); RETURN NULL; END'",
                    "CREATE TRIGGER noted AFTER INSERT OR DELETE ON stock FOR EACH ROW EXECUTE FUNCTION note()",
                    "INSERT INTO stock (have) VALUES (5), (7)", "INSERT INTO sale (stock, price, rate, raw, more) VALUES (1, 9.90, 0.1, '\\x00ff', '{\"a\": 1}')",
                    "INSERT INTO \"Odd \"\"name\" VALUES ('x', NULL), ('x', NULL), ('x', ''), (NULL, NULL)", "SELECT nextval('ahead')");
        }
    }

    @Test
    void everyResetIsExactWithTheAppConnected() throws Exception {
        try (Connection c = app(); PostgresReset reset = PostgresReset.take(server)) {
            State first = reset.saved();
            assertEquals(5, first.tables().size(), first.tables().keySet().toString());
            assertEquals(4, first.counters().size(), first.counters().keySet().toString());
            assertEquals(2 + 1 + 4 + 2, first.rows());
            for (int i = 0; i < 5; i++) {
                run(c, "INSERT INTO stock (have) VALUES (1)", "UPDATE stock SET have = have - 1, best = 1", "INSERT INTO sale (stock) VALUES (3)", "UPDATE stock SET best = NULL",
                        "DELETE FROM sale WHERE id = 1", "DELETE FROM \"Odd \"\"name\" WHERE ctid = (SELECT min(ctid) FROM \"Odd \"\"name\")");
                assertEquals("100", one(c, "SELECT nextval('number')"), "the first number after a reset is the first number again, round " + i);
                assertEquals("21", one(c, "SELECT nextval('ahead')"), "also in the same session, with numbers taken in advance");
                assertEquals("3", one(c, "SELECT max(id) FROM stock"));
                State changed = reset.now();
                assertNotEquals(first.sum(), changed.sum());
                assertEquals(3, changed.tables().get("public.\"Odd \"\"name\"").rows());

                Proof p = reset.reset();
                assertTrue(p.exact() && p.saved().sum().equals(p.restored().sum()));
                assertEquals(4, p.tablesPutBack().size(), p.toString());
                assertEquals(4, p.countersPutBack().size(), p.toString());
                assertEquals(first, reset.now());
                assertEquals("5/10/9.90/2", one(c, "SELECT concat_ws('/', s.have, s.twice, x.price, (SELECT count(*) FROM log)) FROM stock s JOIN sale x ON x.stock = s.id"));
            }
        }
    }

    @Test
    void onlyWhatTheAppReadsCounts() throws Exception {
        PostgresPlace place = new PostgresPlace("", server, () -> 0, () -> null);
        Rules rules = Rules.parse("rules:\n  - {name: have, kind: never_negative, table: stock, value: have}\n");
        try (PairRunner.Saved saved = place.save()) {
            for (int i = 0; i < 2; i++) {
                saved.reset(); // DevBuddy reads every table here
                place.look(rules);
                PairRunner.Reads reads = place.reads();
                try (Connection c = app()) {
                    run(c, "SELECT * FROM sale", "SELECT t FROM \"Odd \"\"name\"", "INSERT INTO log VALUES ('x')");
                }
                assertEquals(java.util.Set.of("sale", "\"Odd \"\"name\""), reads.end(), "round " + i);
            }
            saved.reset();
            PairRunner.Reads none = place.reads();
            assertEquals(java.util.Set.of(), none.end());
            PairRunner.Reads open = place.reads();
            try (Connection c = app()) { // an app that keeps its connection
                run(c, "SELECT * FROM stock");
                assertEquals(java.util.Set.of("stock"), open.end());
            }
        } finally {
            place.close();
        }
    }

    @Test
    void theSameRowsLookTheSameHoweverOftenTheyAreRead() throws Exception {
        try (Connection c = app()) {
            run(c, "CREATE TABLE kinds (id serial PRIMARY KEY, f float8, r real, n numeric, d date, t timestamptz, b boolean, raw bytea, j jsonb, u uuid)",
                    "INSERT INTO kinds (f, r, n, d, t, b, raw, j, u) VALUES (0, 1, 1.50, '2026-01-02', '2026-01-02 03:04:05+01', true, '\\x00ff', '{\"a\": 1}', '00000000-0000-0000-0000-000000000001')");
        }
        PostgresPlace place = new PostgresPlace("", server, () -> 0, () -> null);
        try {
            Rules rules = Rules.parse("rules:\n  - {name: all, kind: value, table: kinds, columns: [f, r, n, d, t, b, raw, j, u]}\n");
            var columns = place.columns(rules, java.util.Set.of("kinds"));
            var values = place.look(rules);
            assertEquals(9, columns.get("kinds").size());
            for (int i = 0; i < 15; i++) {
                assertEquals(columns, place.columns(rules, java.util.Set.of("kinds")), "read " + i);
                assertEquals(values, place.look(rules), "read " + i);
            }
        } finally {
            place.close();
        }
    }

    @Test
    void aCounterAloneIsNoticedAndPutBack() throws Exception {
        try (Connection c = app(); PostgresReset reset = PostgresReset.take(server)) {
            c.setAutoCommit(false);
            run(c, "INSERT INTO stock (have) VALUES (1)");
            c.rollback(); // the row is gone, the number stays used
            State now = reset.now();
            assertEquals(reset.saved().tables(), now.tables());
            assertNotEquals(reset.saved(), now, "rows alone would look restored");
            Proof p = reset.reset();
            assertEquals(List.of(), p.tablesPutBack());
            assertEquals(List.of("public.stock_id_seq"), p.countersPutBack());
            assertEquals("3", one(c, "INSERT INTO stock (have) VALUES (1) RETURNING id"));
            c.commit();
            reset.reset();
        }
    }

    @Test
    void oneChangedValueWithTheSameNumberOfRowsIsNoticed() throws Exception {
        try (Connection c = app(); PostgresReset reset = PostgresReset.take(server)) {
            for (String change : List.of("UPDATE stock SET have = 6 WHERE id = 1", "UPDATE \"Odd \"\"name\" SET \"select\" = '' WHERE ctid = '(0,1)'", "UPDATE sale SET rate = 0.10000000000000002",
                    "UPDATE sale SET at = at + interval '1 microsecond'", "UPDATE stock SET have = 12 - have")) {
                run(c, change);
                State now = reset.now();
                assertEquals(reset.saved().rows(), now.rows());
                assertNotEquals(reset.saved(), now, change);
                assertEquals(1, reset.reset().tablesPutBack().size(), change);
            }
        }
    }

    @Test
    void whatCannotBePutBackExactlyIsAnError() throws Exception {
        try (Connection c = app(); PostgresReset reset = PostgresReset.take(server)) {
            c.setAutoCommit(false);
            run(c, "UPDATE stock SET have = 0");
            assertTrue(assertThrows(ResetFailed.class, reset::reset).getMessage().contains("a transaction was left open"));
            c.rollback();
            c.setAutoCommit(true);
            assertTrue(reset.reset().exact());

            run(c, "SELECT lo_from_bytea(0, 'x')");
            assertTrue(assertThrows(ResetFailed.class, reset::reset).getMessage().contains("not exactly as it was: large objects"));
            run(c, "SELECT lo_unlink(oid) FROM pg_largeobject_metadata");
            assertTrue(reset.reset().exact());

            run(c, "ALTER TABLE log ADD more int");
            assertTrue(assertThrows(ResetFailed.class, reset::reset).getMessage().contains("structure"));
        }
    }

    @Test
    void aLaterStateLeavesTheFirstAlone() throws Exception {
        try (Connection c = app(); PostgresReset first = PostgresReset.take(server)) {
            run(c, "INSERT INTO stock (have) VALUES (1)");
            try (PostgresReset later = PostgresReset.take(server)) {
                run(c, "INSERT INTO stock (have) VALUES (1)");
                assertEquals(3, later.reset().restored().tables().get("public.stock").rows());
            }
            assertEquals(2, first.reset().restored().tables().get("public.stock").rows());
        }
    }

    @Test
    void theAppIsAnOrdinaryUser() throws Exception {
        try (Connection c = app(); PostgresReset reset = PostgresReset.take(server)) {
            for (String no : List.of("COPY log FROM PROGRAM 'echo x'", "SELECT pg_read_file('postgresql.conf')", "CREATE DATABASE other", "SET session_replication_role = replica",
                    "CREATE EXTENSION dblink", "SELECT * FROM devbuddy_saved_1.t0")) {
                assertThrows(SQLException.class, () -> run(c, no), no);
            }
            assertTrue(reset.reset().exact());
        }
        try (Stream<Path> all = Files.walk(server.folder())) {
            String password = server.fill(Map.of("p", "{password}")).get("p");
            for (Path f : all.filter(Files::isRegularFile).filter(f -> f.getFileName().toString().matches(".*\\.(log|conf)|first|owner")).toList()) {
                assertFalse(Files.readString(f).contains(password), f.toString());
            }
        }
        assertEquals("a *** b", server.clean("a " + server.fill(Map.of("p", "{password}")).get("p") + " b"));
    }

    @Test
    void aServerWhoseDevBuddyWasKilledIsRemovedByTheNext() throws Exception {
        Path all = dir.resolve("left");
        PrivatePostgres left = PrivatePostgres.start(all);
        Files.writeString(left.folder().resolve("owner"), "1 1"); // no such program any more
        try (PrivatePostgres next = PrivatePostgres.start(all)) {
            assertFalse(Files.exists(left.folder()));
            assertThrows(SQLException.class, left::admin);
            next.admin().close();
        } finally {
            left.close();
        }
    }

    @Test
    void theSetupNamesTheServer() {
        assertThrows(IllegalArgumentException.class, () -> new PostgresSetup(Map.of("DATABASE_URL", "{url}"), List.of()));
        assertThrows(IllegalArgumentException.class, () -> new PostgresSetup(Map.of("DATABASE_HOST", "{host}"), List.of("python x.py")));
        assertThrows(IllegalArgumentException.class, () -> new PostgresSetup(Map.of("DATABASE_URL", "{url}", "PYTHONPATH", "x"), List.of("python x.py")));
        assertThrows(IllegalArgumentException.class, () -> new PostgresSetup(Map.of("DATABASE_URL", "{url}", "DEVBUDDY_ISOLATION", "x"), List.of("python x.py")));
    }
}
