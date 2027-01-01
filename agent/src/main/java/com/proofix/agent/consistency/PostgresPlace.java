package com.proofix.agent.consistency;

import com.proofix.agent.consistency.Checker.Answer;
import com.proofix.agent.consistency.Checker.Reading;
import com.proofix.agent.consistency.DatabaseReset.ResetFailed;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.LongSupplier;

/** A running app and its private PostgreSQL server, as the {@link PairRunner} uses them. How the app was started is not its business. */
final class PostgresPlace implements PairRunner.Place {

    private final String baseUrl;
    private final PrivatePostgres server;
    private final LongSupplier refused;
    private final SqlitePlace.Ask<Void> check;
    /** Only reads. */
    private final Connection reader;
    /** All of DevBuddy's own, whose reading must not count as the app's. */
    private final java.util.Set<Connection> own = new java.util.HashSet<>();

    PostgresPlace(String baseUrl, PrivatePostgres server, LongSupplier refused, SqlitePlace.Ask<Void> check) throws ResetFailed {
        this.baseUrl = baseUrl;
        this.server = server;
        this.refused = refused;
        this.check = check;
        try {
            reader = server.admin();
            // else the driver reads a query's answers in another format from the sixth time on, and 0 becomes 0.0
            reader.unwrap(org.postgresql.PGConnection.class).setPrepareThreshold(0);
            reader.setAutoCommit(false);
            reader.setReadOnly(true);
            own.add(reader);
        } catch (SQLException e) {
            throw new ResetFailed("the copy's database could not be read" + PostgresReset.why(e));
        }
    }

    @Override
    public String baseUrl() {
        return baseUrl;
    }

    @Override
    public void fits(Rules rules) throws ResetFailed, Rules.Unusable {
        rules.fits(reader);
        done();
    }

    /** Waits for the end of what the app still does after its answers, so nothing half done is read. */
    @Override
    public Map<String, Reading> look(Rules rules) throws ResetFailed, Rules.Unusable {
        try {
            PostgresReset.quiet(reader);
        } catch (SQLException e) {
            throw new ResetFailed("the copy's database could not be read" + PostgresReset.why(e));
        }
        Map<String, Reading> out = rules.look(reader);
        done();
        return out;
    }

    private void done() throws ResetFailed {
        try {
            reader.commit();
        } catch (SQLException e) {
            throw new ResetFailed("the copy's database could not be read" + PostgresReset.why(e));
        }
    }

    @Override
    public PairRunner.Saved save() throws ResetFailed {
        check();
        PostgresReset saved = PostgresReset.take(server);
        own.add(saved.connection());
        return new PairRunner.Saved() {
            @Override
            public void reset() throws ResetFailed {
                saved.reset(); // proves itself, or fails
            }

            @Override
            public void close() {
                own.remove(saved.connection());
                saved.close();
            }
        };
    }

    @Override
    public PairRunner.Reads reads() throws ResetFailed, InterruptedException {
        try {
            Map<String, Long> before = PostgresReads.now(reader, own);
            return () -> {
                try {
                    return PostgresReads.between(before, PostgresReads.now(reader, own));
                } catch (SQLException e) {
                    throw new ResetFailed("the copy's database could not be read" + PostgresReset.why(e));
                }
            };
        } catch (SQLException e) {
            throw new ResetFailed("the copy's database could not be read" + PostgresReset.why(e));
        }
    }

    @Override
    public Map<String, String> tables() throws ResetFailed {
        try {
            PostgresReset.quiet(reader);
            Map<String, String> out = new TreeMap<>();
            PostgresReset.sums(reader).forEach((name, t) -> out.put(name.replaceFirst("^public\\.", ""), t.rows() + " " + t.sum()));
            reader.commit();
            return out;
        } catch (SQLException e) {
            throw new ResetFailed("the copy's database could not be read" + PostgresReset.why(e));
        }
    }

    @Override
    public Map<String, Map<String, Columns.Print>> columns(Rules rules, java.util.Set<String> tables) throws ResetFailed {
        try {
            Map<String, Map<String, Columns.Print>> out = new TreeMap<>();
            var watches = rules.watches(reader);
            for (String t : tables) { // the name is quoted already where it must be
                if (t.equals(PostgresReset.LARGE)) out.put(t, Map.of("content", Columns.Print.NONE));
                else out.put(t, Columns.of(reader, t, t.startsWith("\"") ? t.substring(1, t.length() - 1).replace("\"\"", "\"") : t, watches));
            }
            reader.commit();
            return out;
        } catch (SQLException e) {
            throw new ResetFailed("the copy's database could not be read" + PostgresReset.why(e));
        }
    }

    @Override
    public void close() {
        try {
            reader.close();
        } catch (SQLException e) {
            // it goes with the server
        }
    }

    @Override
    public void check() throws ResetFailed {
        check.get();
    }

    @Override
    public long lockedLines() {
        return refused.getAsLong();
    }

    @Override
    public Answer refusal() {
        return Answer.CONFLICT;
    }
}
