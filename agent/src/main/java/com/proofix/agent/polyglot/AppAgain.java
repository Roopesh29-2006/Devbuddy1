package com.proofix.agent.polyglot;

/**
 * The person's running app, and one more start of it. DevBuddy's own tracing makes pages slower, so a page's times come
 * from a start without it, and what is inside its requests from a start with it.
 */
public interface AppAgain {

    /** {@code inside}: null when nothing can be seen inside the requests; {@code login}: null for nobody. */
    record Running(boolean traced, InsideLook inside, TestLogin login) {}

    /** The app didn't start again, or its one login failed: there is no result, and nothing is tried again. */
    final class NotStarted extends RuntimeException {
        public final boolean stopped;

        public NotStarted(String why, boolean stopped) {
            super(why);
            this.stopped = stopped;
        }
    }

    /** How often the app is started for one check, each time with at most one login: 0, 1, or 2 when its code has changed. */
    int starts();

    /** The app as it runs; started again first when its code has changed since its start. */
    Running first();

    /** The app after the other kind of start; only when {@link #starts} isn't 0. */
    Running other();

    /** Only the running app: for one that DevBuddy didn't start, or can't look into. */
    static AppAgain asItRuns(InsideLook inside, TestLogin login) {
        return new AppAgain() {
            @Override
            public int starts() {
                return 0;
            }

            @Override
            public Running first() {
                return new Running(inside != null && inside.off() == null, inside, login);
            }

            @Override
            public Running other() {
                throw new IllegalStateException("only one start");
            }
        };
    }
}
