package com.proofix.agent.consistency;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Which tables of a private PostgreSQL server were read between two moments, from the server's own counters. A connection
 * tells its counts when it closes, or at the latest after ten idle seconds, so both moments wait for that.
 */
final class PostgresReads {
    private PostgresReads() {}

    private static final long TOLD_MS = 10_500;

    /** How often each table was looked into so far; {@code own}: DevBuddy's connections, which must not count. */
    static Map<String, Long> now(Connection reader, Set<Connection> own) throws SQLException, InterruptedException {
        Set<Integer> ours = new TreeSet<>();
        for (Connection c : own) {
            try (Statement s = c.createStatement()) {
                try (ResultSet r = s.executeQuery("SELECT pg_backend_pid(), pg_stat_force_next_flush()")) {
                    r.next();
                    ours.add(r.getInt(1));
                }
            }
            if (!c.getAutoCommit()) c.commit();
        }
        long until = System.nanoTime() + TOLD_MS * 1_000_000;
        while (System.nanoTime() < until && others(reader, ours) > 0) Thread.sleep(100);
        Thread.sleep(50); // a closed connection is gone a moment after it told
        Map<String, Long> out = new TreeMap<>();
        try (Statement s = reader.createStatement(); ResultSet r = s.executeQuery("SELECT format('%I.%I', schemaname, relname), coalesce(seq_scan, 0) + coalesce(idx_scan, 0) FROM pg_stat_user_tables "
                + "WHERE schemaname !~ '^devbuddy_saved_'")) {
            while (r.next()) out.put(r.getString(1).replaceFirst("^public\\.", ""), r.getLong(2));
        }
        reader.commit();
        return out;
    }

    private static int others(Connection reader, Set<Integer> ours) throws SQLException {
        int n = 0;
        try (Statement s = reader.createStatement(); ResultSet r = s.executeQuery("SELECT pid FROM pg_stat_activity WHERE datname = current_database() AND backend_type = 'client backend'")) {
            while (r.next()) if (!ours.contains(r.getInt(1))) n++;
        }
        reader.commit();
        return n;
    }

    static Set<String> between(Map<String, Long> before, Map<String, Long> after) {
        Set<String> out = new TreeSet<>();
        after.forEach((t, n) -> {
            if (n > before.getOrDefault(t, 0L)) out.add(t);
        });
        return out;
    }
}
