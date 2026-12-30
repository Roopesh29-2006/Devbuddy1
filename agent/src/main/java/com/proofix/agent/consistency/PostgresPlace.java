package com.proofix.agent.consistency;

import com.proofix.agent.consistency.Checker.Answer;
import com.proofix.agent.consistency.Checker.Reading;
import com.proofix.agent.consistency.DatabaseReset.ResetFailed;
import com.proofix.agent.polyglot.IsolatedCopy;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;

/** A safe copy with a private PostgreSQL server, as the {@link PairRunner} uses it. */
final class PostgresPlace implements PairRunner.Place {

    private final IsolatedCopy copy;
    /** Only reads; it ends with the server. */
    private final Connection reader;

    PostgresPlace(IsolatedCopy copy) throws ResetFailed {
        this.copy = copy;
        try {
            reader = copy.postgres().admin();
            reader.setAutoCommit(false);
            reader.setReadOnly(true);
        } catch (SQLException e) {
            throw new ResetFailed("the copy's database could not be read" + PostgresReset.why(e));
        }
    }

    @Override
    public String baseUrl() {
        return copy.baseUrl();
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
        try {
            PostgresReset saved = copy.savePostgres();
            return new PairRunner.Saved() {
                @Override
                public void reset() throws ResetFailed {
                    saved.reset(); // proves itself, or fails
                }

                @Override
                public void close() {
                    saved.close();
                }
            };
        } catch (IsolatedCopy.Refused e) {
            throw new ResetFailed(e.getMessage());
        }
    }

    @Override
    public long lockedLines() {
        return copy.lockedLines();
    }

    @Override
    public Answer refusal() {
        return Answer.CONFLICT;
    }
}
