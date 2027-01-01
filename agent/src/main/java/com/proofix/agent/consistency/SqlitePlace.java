package com.proofix.agent.consistency;

import com.proofix.agent.consistency.Checker.Reading;
import com.proofix.agent.consistency.DatabaseReset.ResetFailed;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.LongSupplier;

/** A running app and its SQLite databases, as the {@link PairRunner} uses them. How the app was started is not its business. */
final class SqlitePlace implements PairRunner.Place {

    /** Something that is asked of whoever started the app. */
    interface Ask<T> {
        T get() throws ResetFailed;
    }

    private final String baseUrl;
    private final Ask<List<Path>> databases;
    private final Ask<DatabaseReset> save;
    private final LongSupplier locked;
    private final Ask<Void> check;
    /** What the app has read so far, one line each time: something of its own, a tab and the table; null when nobody can tell. */
    private final Ask<java.util.Set<String>> reads;

    SqlitePlace(String baseUrl, Ask<List<Path>> databases, Ask<DatabaseReset> save, LongSupplier locked, Ask<Void> check) {
        this(baseUrl, databases, save, locked, check, null);
    }

    SqlitePlace(String baseUrl, Ask<List<Path>> databases, Ask<DatabaseReset> save, LongSupplier locked, Ask<Void> check, Ask<java.util.Set<String>> reads) {
        this.reads = reads;
        this.baseUrl = baseUrl;
        this.databases = databases;
        this.save = save;
        this.locked = locked;
        this.check = check;
    }

    @Override
    public String baseUrl() {
        return baseUrl;
    }

    @Override
    public void fits(Rules rules) throws ResetFailed, Rules.Unusable {
        rules.fits(databases.get());
    }

    @Override
    public Map<String, Reading> look(Rules rules) throws ResetFailed, Rules.Unusable {
        return rules.look(databases.get());
    }

    @Override
    public PairRunner.Saved save() throws ResetFailed {
        DatabaseReset saved = save.get();
        return new PairRunner.Saved() {
            @Override
            public void reset() throws ResetFailed {
                saved.reset();
            }

            @Override
            public void close() {
                saved.close();
            }
        };
    }

    @Override
    public PairRunner.Reads reads() throws ResetFailed, InterruptedException {
        if (reads == null) return null;
        Thread.sleep(60); // the guard tells of a table once in 50 ms
        java.util.Set<String> before = reads.get();
        return () -> {
            java.util.Set<String> out = new java.util.TreeSet<>();
            for (String line : reads.get()) if (!before.contains(line)) out.add(line.substring(line.indexOf('\t') + 1));
            return out;
        };
    }

    @Override
    public Map<String, String> tables() throws ResetFailed {
        Map<String, String> out = new TreeMap<>();
        for (Path db : databases.get()) {
            try (Connection c = DatabaseReset.reader(db); Statement s = c.createStatement()) {
                List<String> names = new ArrayList<>();
                try (ResultSet r = s.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite!_%' ESCAPE '!' AND sql NOT LIKE 'CREATE VIRTUAL%'")) {
                    while (r.next()) names.add(r.getString(1));
                }
                for (String t : names) {
                    StringBuilder rows = new StringBuilder();
                    int count = 0;
                    try (ResultSet r = s.executeQuery("SELECT * FROM \"" + t.replace("\"", "\"\"") + "\"")) {
                        int columns = r.getMetaData().getColumnCount();
                        while (r.next()) {
                            count++;
                            for (int i = 1; i <= columns; i++) {
                                byte[] b = r.getBytes(i);
                                rows.append(b == null ? "-" : b.length + ":" + java.util.HexFormat.of().formatHex(b)).append(',');
                            }
                        }
                    }
                    out.merge(t, count + " " + PostgresReset.sha(rows.toString()), (x, y) -> x + y);
                }
            } catch (SQLException e) {
                throw new ResetFailed("the copy's database could not be read (" + e.getClass().getSimpleName() + ")");
            }
        }
        return out;
    }

    @Override
    public Map<String, Map<String, Columns.Print>> columns(Rules rules, java.util.Set<String> tables) throws ResetFailed {
        Map<String, Map<String, Columns.Print>> out = new TreeMap<>();
        for (Path db : databases.get()) {
            try (Connection c = DatabaseReset.reader(db)) {
                var watches = rules.watches(c);
                for (String t : tables) {
                    try (java.sql.PreparedStatement q = c.prepareStatement("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?")) {
                        q.setString(1, t);
                        try (ResultSet r = q.executeQuery()) {
                            if (!r.next()) continue;
                        }
                    }
                    out.putIfAbsent(t, Columns.of(c, "\"" + t.replace("\"", "\"\"") + "\"", t, watches));
                }
            } catch (SQLException e) {
                throw new ResetFailed("the copy's database could not be read (" + e.getClass().getSimpleName() + ")");
            }
        }
        return out;
    }

    @Override
    public long lockedLines() {
        return locked.getAsLong();
    }

    @Override
    public void check() throws ResetFailed {
        check.get();
    }
}
