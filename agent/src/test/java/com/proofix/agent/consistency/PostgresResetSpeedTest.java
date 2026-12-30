package com.proofix.agent.consistency;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** A check resets the database hundreds of times: the last reset must cost what the first ones cost. */
class PostgresResetSpeedTest {

    private static final int ROWS = 20_000;
    private static final int RESETS = 200;
    /** The server, the disk cache and Java get faster at first; that must not hide a slowdown. */
    private static final int WARM_UP = 20;

    @TempDir
    Path dir;

    private static void run(Connection c, String... sql) throws SQLException {
        try (Statement s = c.createStatement()) {
            for (String q : sql) s.execute(q);
        }
    }

    private static long number(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
            r.next();
            return r.getLong(1);
        }
    }

    /** The middle one of five resets, each after one changed row, in ms. */
    private static double five(Connection c, PostgresReset reset) throws Exception {
        double[] ms = new double[5];
        for (int i = 0; i < 5; i++) ms[i] = one(c, reset);
        Arrays.sort(ms);
        return ms[2];
    }

    private static double one(Connection c, PostgresReset reset) throws Exception {
        run(c, "UPDATE part SET quantity = quantity + 1, batch = 'other' WHERE id = 7");
        long from = System.nanoTime();
        assertTrue(reset.reset().exact());
        return (System.nanoTime() - from) / 1e6;
    }

    @Test
    void reset200CostsWhatTheFirstOnesCost() throws Exception {
        try (PrivatePostgres server = PrivatePostgres.start(dir.resolve("postgres")); Connection c = server.admin()) {
            run(c, "CREATE TABLE part (id serial PRIMARY KEY, batch text, quantity int, note text)",
                    "INSERT INTO part (batch, quantity, note) SELECT 'b' || g, 10, repeat('x', 40) FROM generate_series(1, " + ROWS + ") g", "CREATE INDEX ON part (batch)");
            try (PostgresReset reset = PostgresReset.take(server)) {
                // a big change also comes back exactly
                run(c, "UPDATE part SET quantity = 0 WHERE id % 2 = 0", "DELETE FROM part WHERE id % 5 = 0", "INSERT INTO part (batch) SELECT 'n' FROM generate_series(1, 3000)");
                assertTrue(reset.reset().exact());
                for (int i = 1; i < WARM_UP; i++) one(c, reset);
                long size = number(c, "SELECT pg_total_relation_size('part')");
                double first = five(c, reset);
                for (int i = WARM_UP + 5; i < RESETS - 5; i++) one(c, reset);
                double last = five(c, reset);
                // a busy moment of the computer goes away, dead rows don't
                for (int i = 0; i < 2 && last > first * 1.2; i++) last = five(c, reset);
                long now = number(c, "SELECT pg_total_relation_size('part')");
                System.out.printf("reset after the warm-up %.0f ms, reset %d %.0f ms; table %d KB, then %d KB%n", first, RESETS, last, size / 1024, now / 1024);
                assertTrue(now <= size * 1.2, "the table grew from " + size + " to " + now);
                assertTrue(last <= first * 1.2, "a reset took " + first + " ms, and " + last + " ms at the end");
                assertEquals(ROWS, number(c, "SELECT count(*) FROM part"));
            }
        } catch (PrivatePostgres.Unavailable e) {
            assumeTrue(!e.getMessage().contains("not installed"), e.getMessage());
            throw e;
        }
    }
}
