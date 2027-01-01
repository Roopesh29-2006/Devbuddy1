package com.proofix.agent.consistency;

import com.proofix.agent.consistency.DatabaseReset.ResetFailed;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Puts the database of a {@link PrivatePostgres} back to one moment, while the app stays connected: the rows that differ, and
 * only those, so that tables don't grow from reset to reset, and the counters behind automatic numbers, which PostgreSQL itself never takes back, not even after a rollback.
 *
 * <p>Every reset proves itself: the number of rows and a checksum of the rows of every table, and every counter, are read from
 * the database again and compared with those of the saved moment. Anything else than equal is {@link ResetFailed}.
 */
public final class PostgresReset implements AutoCloseable {

    private static final int WAIT_MS = 5_000;
    /** Tables and counters of the app; never those of PostgreSQL or the saved ones. */
    private static final String OURS = "n.nspname !~ '^(pg_|devbuddy_saved_)' AND n.nspname <> 'information_schema' AND c.relpersistence <> 't'";
    static final String LARGE = "large objects";
    private static final AtomicLong NUMBERS = new AtomicLong();

    /** {@code sum}: of all rows, in no order; equal only when the content is. Never the content itself. */
    public record Table(long rows, String sum) {}

    /** {@code last}: the last number given; {@code used}: false when it is still to be given. */
    public record Counter(long last, boolean used) {}

    /** All there is, at one moment. {@code structure}: a checksum of tables, columns, constraints and triggers. */
    public record State(Map<String, Table> tables, Map<String, Counter> counters, String structure) {
        public long rows() {
            return tables.values().stream().mapToLong(Table::rows).sum();
        }

        /** One checksum for everything in this state. */
        public String sum() {
            return sha(new TreeMap<>(tables) + "|" + new TreeMap<>(counters) + "|" + structure);
        }
    }

    /** What one reset did and found: {@code saved} and {@code restored} were read from the database at two different times. */
    public record Proof(State saved, State restored, List<String> tablesPutBack, List<String> countersPutBack) {
        public boolean exact() {
            return saved.equals(restored);
        }
    }

    record Source(String name, boolean view) {}

    private final Connection c;
    private final String schema = "devbuddy_saved_" + NUMBERS.incrementAndGet();
    /** Table to the columns that can be written; computed ones come back by themselves. */
    private final Map<String, String> columns = new TreeMap<>();
    private final List<String> tables = new ArrayList<>();
    private State saved;

    private PostgresReset(Connection c) {
        this.c = c;
    }

    /** Saves the state of the server's database, inside that database, where the app's user can't see it. */
    public static PostgresReset take(PrivatePostgres server) throws ResetFailed {
        PostgresReset r = null;
        try {
            r = new PostgresReset(server.admin());
            r.save();
            return r;
        } catch (SQLException e) {
            if (r != null) r.close();
            throw new ResetFailed("the copy's database could not be saved" + why(e));
        } catch (ResetFailed e) {
            if (r != null) r.close();
            throw e;
        }
    }

    private void save() throws SQLException, ResetFailed {
        c.setAutoCommit(false);
        try (Statement s = c.createStatement()) {
            // the text of a row, which the checksum reads, must not depend on settings
            s.execute("SET timezone = 'UTC'; SET datestyle = 'ISO, YMD'; SET intervalstyle = 'postgres'; SET bytea_output = 'hex'; SET extra_float_digits = 1; "
                    + "SET synchronize_seqscans = off; SET search_path = pg_catalog; SET lock_timeout = " + WAIT_MS);
            c.commit();
            quiet();
            for (Source t : tables(c)) if (!t.view()) tables.add(t.name());
            if (tables.isEmpty()) throw new ResetFailed("there is no table to save");
            lock(s);
            // a session of the app would keep numbers it took in advance, and use them after the reset
            List<String> ahead = strings(s, "SELECT format('%I.%I', n.nspname, c.relname) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace "
                    + "JOIN pg_sequence q ON q.seqrelid = c.oid WHERE q.seqcache > 1 AND " + OURS);
            for (String q : ahead) s.execute("ALTER SEQUENCE " + q + " CACHE 1");
            s.execute("CREATE SCHEMA " + schema);
            for (int i = 0; i < tables.size(); i++) {
                String t = tables.get(i);
                String cols = String.join(", ", strings(s, "SELECT quote_ident(attname) FROM pg_attribute WHERE attrelid = " + literal(t)
                        + "::regclass AND attnum > 0 AND NOT attisdropped AND attgenerated = '' ORDER BY attnum"));
                columns.put(t, cols);
                s.execute("CREATE UNLOGGED TABLE " + schema + ".t" + i + " AS SELECT " + cols + " FROM ONLY " + t);
                s.execute("ANALYZE " + schema + ".t" + i);
            }
            saved = state(s);
            c.commit();
        } catch (SQLException | ResetFailed e) {
            c.rollback();
            throw e;
        }
    }

    Connection connection() {
        return c;
    }

    /** The state at the saved moment. */
    public State saved() {
        return saved;
    }

    /** The state now, read from the database. */
    public State now() throws ResetFailed {
        try (Statement s = c.createStatement()) {
            State now = state(s);
            c.commit();
            return now;
        } catch (SQLException e) {
            throw new ResetFailed("the copy's database could not be read" + why(e));
        }
    }

    /** Puts everything back and proves it. No request may be running; one that is makes this fail. */
    public Proof reset() throws ResetFailed {
        try (Statement s = c.createStatement()) {
            quiet();
            lock(s);
            State before = state(s);
            if (!before.structure().equals(saved.structure())) throw new ResetFailed("the app changed the structure of its database (tables, columns or rules), which a reset can't put back");
            List<String> changed = tables.stream().filter(t -> !saved.tables().get(t).equals(before.tables().get(t))).toList();
            s.execute("SET LOCAL session_replication_role = replica"); // no triggers, and any order of tables
            s.execute("SET LOCAL enable_nestloop = off; SET LOCAL work_mem = '64MB'"); // a table that just grew has no statistics yet
            for (String t : changed) {
                s.execute(columns.get(t).isEmpty() ? "DELETE FROM ONLY " + t
                        : "DELETE FROM ONLY " + t + " WHERE ctid = ANY (ARRAY(" + without(columns.get(t), "ONLY " + t, schema + ".t" + tables.indexOf(t)) + "))");
            }
            for (String t : changed) {
                String cols = columns.get(t);
                String from = schema + ".t" + tables.indexOf(t);
                if (!cols.isEmpty()) s.execute("INSERT INTO " + t + " (" + cols + ") OVERRIDING SYSTEM VALUE SELECT " + cols + " FROM " + from
                        + " WHERE ctid = ANY (ARRAY(" + without(cols, from, "ONLY " + t) + "))");
            }
            List<String> counters = new ArrayList<>();
            for (Map.Entry<String, Counter> e : saved.counters().entrySet()) {
                if (e.getValue().equals(before.counters().get(e.getKey()))) continue;
                s.execute("SELECT setval(" + literal(e.getKey()) + "::regclass, " + e.getValue().last() + ", " + e.getValue().used() + ")");
                counters.add(e.getKey());
            }
            State after = state(s);
            if (!after.equals(saved)) throw new ResetFailed("the copy's database is not exactly as it was: " + differs(saved, after));
            c.commit();
            if (!changed.isEmpty()) { // the rows that were deleted leave room behind; it is used again only after this
                c.setAutoCommit(true);
                try {
                    s.execute("VACUUM " + String.join(", ", changed));
                } finally {
                    c.setAutoCommit(false);
                }
            }
            return new Proof(saved, after, changed, counters);
        } catch (SQLException e) {
            back();
            throw new ResetFailed("the copy's database could not be put back" + why(e));
        } catch (ResetFailed e) {
            back();
            throw e;
        }
    }

    /** Where the rows of {@code in} are that {@code other} doesn't have; of rows that are the same, as many as are too many. */
    private static String without(String cols, String in, String other) {
        String rows = " AS r, row_number() OVER (PARTITION BY ROW(" + cols + ")::text COLLATE \"C\") AS n FROM ";
        return "SELECT a.at FROM (SELECT ctid AS at, ROW(" + cols + ")::text COLLATE \"C\"" + rows + in + ") a LEFT JOIN (SELECT ROW(" + cols + ")::text COLLATE \"C\"" + rows + other
                + ") b USING (r, n) WHERE b.n IS NULL";
    }

    /** The app may finish its work just after it answered; a transaction that stays open would keep seeing the old rows. */
    private void quiet() throws SQLException, ResetFailed {
        quiet(c);
    }

    /** Waits until no program works in the database of {@code c}, which must not commit by itself. */
    static void quiet(Connection c) throws SQLException, ResetFailed {
        long until = System.nanoTime() + WAIT_MS * 1_000_000L;
        while (true) {
            try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() "
                    + "AND pid <> pg_backend_pid() AND backend_type = 'client backend' AND state IS DISTINCT FROM 'idle'")) {
                r.next();
                boolean none = r.getInt(1) == 0;
                c.commit(); // pg_stat_activity stays the same within a transaction
                if (none) return;
            }
            if (System.nanoTime() > until) throw new ResetFailed("the app still uses its database after " + WAIT_MS / 1000 + " s: a request is running, or a transaction was left open");
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ResetFailed("it was stopped");
            }
        }
    }

    private void lock(Statement s) throws SQLException {
        s.execute("LOCK TABLE ONLY " + String.join(", ONLY ", tables) + " IN EXCLUSIVE MODE");
    }

    static List<Source> tables(Connection c) throws SQLException {
        List<Source> out = new ArrayList<>();
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT format('%I.%I', n.nspname, c.relname), c.relkind = 'm' FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace "
                + "WHERE c.relkind IN ('r', 'm') AND " + OURS + " ORDER BY 1")) {
            while (r.next()) out.add(new Source(r.getString(1), r.getBoolean(2)));
        }
        return out;
    }

    private State state(Statement s) throws SQLException {
        Map<String, Table> all = sums(c);
        List<String> names = strings(s, "SELECT format('%I.%I', n.nspname, c.relname) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace WHERE c.relkind = 'S' AND " + OURS);
        Map<String, Counter> counters = new TreeMap<>();
        if (!names.isEmpty()) try (ResultSet r = s.executeQuery(String.join(" UNION ALL ", names.stream().map(n -> "SELECT " + literal(n) + ", last_value, is_called FROM " + n).toList()))) {
            while (r.next()) counters.put(r.getString(1), new Counter(r.getLong(2), r.getBoolean(3)));
        }
        String from = " FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace ";
        List<String> structure = strings(s, "SELECT x FROM (SELECT concat_ws(' ', 'c', c.oid, c.relkind, n.nspname, c.relname) AS x" + from + "WHERE " + OURS
                + " UNION ALL SELECT concat_ws(' ', 'a', c.oid, a.attnum, a.attname, a.atttypid, a.atttypmod, a.attnotnull, a.attisdropped)" + from + "JOIN pg_attribute a ON a.attrelid = c.oid WHERE a.attnum > 0 AND " + OURS
                + " UNION ALL SELECT concat_ws(' ', 'k', k.oid, c.oid, pg_get_constraintdef(k.oid))" + from + "JOIN pg_constraint k ON k.conrelid = c.oid WHERE " + OURS
                + " UNION ALL SELECT concat_ws(' ', 't', t.oid, c.oid, t.tgenabled)" + from + "JOIN pg_trigger t ON t.tgrelid = c.oid WHERE " + OURS
                + " UNION ALL SELECT concat_ws(' ', 's', q.*::text)" + from + "JOIN pg_sequence q ON q.seqrelid = c.oid WHERE " + OURS + ") y ORDER BY x");
        return new State(all, counters, sha(String.join("\n", structure)));
    }

    /** The rows of every table, as a number and a checksum. */
    static Map<String, Table> sums(Connection c) throws SQLException {
        List<String> each = new ArrayList<>();
        for (Source t : tables(c)) each.add(sum(t.name(), "devbuddy_row::text", (t.view() ? "" : "ONLY ") + t.name() + " AS devbuddy_row"));
        each.add(sum(LARGE, "loid || ' ' || pageno || ' ' || encode(data, 'hex')", "pg_largeobject"));
        Map<String, Table> all = new TreeMap<>();
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(String.join(" UNION ALL ", each))) {
            while (r.next()) all.put(r.getString(1), new Table(r.getLong(2), r.getString(3)));
        }
        return all;
    }

    private static String sum(String name, String row, String from) {
        return "SELECT " + literal(name) + ", count(*), encode(sha256(convert_to(coalesce(string_agg(h, '' ORDER BY h), ''), 'UTF8')), 'hex') "
                + "FROM (SELECT encode(sha256(convert_to(" + row + ", 'UTF8')), 'hex') COLLATE \"C\" AS h FROM " + from + ") x";
    }

    /** Names of what is different; never values. */
    private static String differs(State a, State b) {
        List<String> out = new ArrayList<>();
        a.tables().forEach((n, t) -> {
            if (!t.equals(b.tables().get(n))) out.add(n);
        });
        a.counters().forEach((n, t) -> {
            if (!t.equals(b.counters().get(n))) out.add(n);
        });
        return out.isEmpty() ? "its structure" : String.join(", ", out.subList(0, Math.min(5, out.size())));
    }

    private static List<String> strings(Statement s, String sql) throws SQLException {
        List<String> out = new ArrayList<>();
        try (ResultSet r = s.executeQuery(sql)) {
            while (r.next()) out.add(r.getString(1));
        }
        return out;
    }

    private static String literal(String s) {
        return "'" + s.replace("'", "''") + "'";
    }

    static String sha(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The state's code only: a message could hold values. */
    static String why(SQLException e) {
        return "55P03".equals(e.getSQLState()) ? ": the app still uses it after " + WAIT_MS / 1000 + " s" : " (PostgreSQL error " + e.getSQLState() + ")";
    }

    private void back() {
        try {
            c.rollback();
        } catch (SQLException e) {
            // the server is gone
        }
    }

    @Override
    public void close() {
        try (c) {
            c.rollback();
            try (Statement s = c.createStatement()) {
                s.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            }
            c.commit();
        } catch (SQLException e) {
            // it goes with the server
        }
    }
}
