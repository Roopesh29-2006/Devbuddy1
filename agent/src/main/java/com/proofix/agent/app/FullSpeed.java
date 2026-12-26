package com.proofix.agent.app;

import com.proofix.runner.angio.Measurement;
import com.sun.jna.Function;
import com.sun.jna.Memory;
import com.sun.jna.NativeLibrary;
import com.sun.jna.Pointer;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Windows runs programs without a window in front in an energy saving mode, on slow cores at a low speed: measured on one
 * laptop, a fifth of its power. A load test then calls a fast app slow. DevBuddy asks for normal speed for itself and for
 * the programs it started, never for others. It changes no setting of the computer and ends with each program.
 * {@value #ENV}=off turns it off. Every report and saved result says which it was: times with and without it differ a lot.
 */
public final class FullSpeed {
    private FullSpeed() {}

    public static final String ENV = "DEVBUDDY_FULL_SPEED";
    /** The field of a saved result; its value is a {@link State}'s word. */
    public static final String FIELD = "fullSpeed";

    private static final int SET_INFORMATION = 0x0200;
    private static final int POWER_THROTTLING = 4;
    private static final int EXECUTION_SPEED = 1;
    private static final int TIMER_RESOLUTION = 4;
    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
    private static final State WANTED = wanted(System.getenv(ENV), WINDOWS);
    private static volatile boolean refused;

    static {
        Measurement.fullSpeed = FullSpeed::status; // the run folders are written by the runner
    }

    enum State {
        ON("on", "Full speed (Windows): on, for DevBuddy and the programs it starts."),
        OFF("off", "Full speed (Windows): off (" + ENV + "). Windows may slow the app down."),
        REFUSED("refused", "Full speed (Windows): asked for, but Windows refused. It may slow the app down."),
        NOT_WINDOWS("not Windows", "Full speed: not used, only Windows needs it.");

        final String word;
        final String line;

        State(String word, String line) {
            this.word = word;
            this.line = line;
        }
    }

    /** On unless the variable says off, 0, false or no. */
    static State wanted(String variable, boolean windows) {
        if (!windows) return State.NOT_WINDOWS;
        String v = variable == null ? "" : variable.strip().toLowerCase(Locale.ROOT);
        return Set.of("off", "0", "false", "no").contains(v) ? State.OFF : State.ON;
    }

    private static State state() {
        return WANTED == State.ON && refused ? State.REFUSED : WANTED;
    }

    /** For saved results: "on", "off", "refused" or "not Windows". */
    public static String status() {
        return state().word;
    }

    /** For reports: the same as a sentence. */
    public static String line() {
        return state().line;
    }

    /** For DevBuddy itself, which sends the requests; called once at its start. */
    public static void own() {
        if (WANTED == State.ON && !ask(ProcessHandle.current().pid())) refused = true;
    }

    /** For DevBuddy itself and for {@code p} and everything it starts, as long as it runs. */
    public static void keep(Process p) {
        if (WANTED != State.ON) return;
        Thread.ofPlatform().daemon().name("devbuddy-full-speed").start(() -> {
            Set<Long> done = new HashSet<>();
            own();
            try {
                for (int i = 0; p.isAlive(); i++) {
                    if (done.add(p.pid()) && !ask(p.pid()) && p.isAlive()) refused = true;
                    p.descendants().forEach(h -> {
                        if (done.add(h.pid()) && !ask(h.pid()) && h.isAlive()) refused = true;
                    });
                    Thread.sleep(i < 20 ? 250 : 2000); // a start script starts the real program a moment later
                }
            } catch (InterruptedException | RuntimeException e) {
                // the app still runs, only perhaps slower
            }
        });
    }

    /** Whether Windows agreed; false elsewhere. */
    static boolean ask(long pid) {
        if (!WINDOWS) return false;
        try {
            NativeLibrary kernel = NativeLibrary.getInstance("kernel32");
            Pointer process = kernel.getFunction("OpenProcess", Function.ALT_CONVENTION).invokePointer(new Object[] {SET_INFORMATION, 0, (int) pid});
            if (process == null) return false;
            try (Memory state = new Memory(12)) { // version, what is decided here, what of it is throttled: nothing
                state.setInt(0, 1);
                state.setInt(4, EXECUTION_SPEED | TIMER_RESOLUTION);
                state.setInt(8, 0);
                return kernel.getFunction("SetProcessInformation", Function.ALT_CONVENTION).invokeInt(new Object[] {process, POWER_THROTTLING, state, 12}) != 0;
            } finally {
                kernel.getFunction("CloseHandle", Function.ALT_CONVENTION).invokeInt(new Object[] {process});
            }
        } catch (RuntimeException | LinkageError e) {
            return false; // an older Windows
        }
    }
}
