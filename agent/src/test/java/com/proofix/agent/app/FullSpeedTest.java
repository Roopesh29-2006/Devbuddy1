package com.proofix.agent.app;

import com.sun.jna.Function;
import com.sun.jna.Memory;
import com.sun.jna.NativeLibrary;
import com.sun.jna.Pointer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Windows slowed the tested app to a fifth, and a page that sustains 10,000 users "couldn't". */
class FullSpeedTest {
    @Test
    @EnabledOnOs(OS.WINDOWS)
    void windowsAgreesForOwnProgramsAndAnEndedOneIsNoError() throws Exception {
        assertTrue(FullSpeed.ask(ProcessHandle.current().pid()));
        Process p = new ProcessBuilder(ProcessHandle.current().info().command().orElse("java"), "-version").redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        FullSpeed.keep(p);
        p.waitFor();
        assertFalse(FullSpeed.ask(0));
    }

    @Test
    void itIsOnUnlessTheVariableSaysOtherwise() {
        for (String on : new String[] {null, "", "on", "1", "true", "anything"}) assertEquals(FullSpeed.State.ON, FullSpeed.wanted(on, true), on);
        for (String off : List.of("off", " OFF ", "0", "false", "no")) assertEquals(FullSpeed.State.OFF, FullSpeed.wanted(off, true), off);
        assertEquals(FullSpeed.State.NOT_WINDOWS, FullSpeed.wanted(null, false));
    }

    /** A DevBuddy of its own for each setting: Windows itself is asked what holds for the program it started. */
    @Test
    @EnabledOnOs(OS.WINDOWS)
    void theSwitchDecidesWhatWindowsIsAskedAndWhatIsWritten() throws Exception {
        assertEquals("on 5 0 Full speed (Windows): on, for DevBuddy and the programs it starts.", inOwnProgram(null));
        assertEquals("off 0 0 Full speed (Windows): off (DEVBUDDY_FULL_SPEED). Windows may slow the app down.", inOwnProgram("off"));
    }

    @Test
    void theRunFoldersAndThePagesResultsSayWhichItWas() {
        assertEquals(FullSpeed.status(), com.proofix.runner.angio.Measurement.fullSpeed.get());
        com.proofix.agent.ui.Events events = new com.proofix.agent.ui.Events();
        for (String type : List.of("quick_check_done", "sweep_done", "proof", "setting_test", "report", "notice")) events.emit(type, java.util.Map.of());
        assertEquals(5, events.after(0).stream().filter(e -> FullSpeed.status().equals(e.get("fullSpeed"))).count(), "all but the notice");
    }

    private static String inOwnProgram(String setting) throws Exception {
        ProcessBuilder b = new ProcessBuilder(java(), "-cp", System.getProperty("java.class.path"), Starter.class.getName());
        b.environment().remove(FullSpeed.ENV);
        if (setting != null) b.environment().put(FullSpeed.ENV, setting);
        Process p = b.redirectError(ProcessBuilder.Redirect.DISCARD).start();
        p.getOutputStream().close();
        return new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
    }

    private static String java() {
        return ProcessHandle.current().info().command().orElse("java");
    }

    /** Starts a program that waits, as DevBuddy starts an app, and prints what Windows says about it. */
    static final class Starter {
        public static void main(String[] args) throws Exception {
            if (args.length > 0) {
                System.in.read(); // the app: until its starter closes it
                return;
            }
            Process app = new ProcessBuilder(java(), "-cp", System.getProperty("java.class.path"), Starter.class.getName(), "app").start();
            try {
                FullSpeed.keep(app);
                String said = throttling(app.pid());
                for (int i = 0; i < 40 && said.equals("0 0"); i++) { // asked by a thread of its own
                    Thread.sleep(50);
                    said = throttling(app.pid());
                }
                System.out.println(FullSpeed.status() + " " + said + " " + FullSpeed.line());
            } finally {
                app.destroyForcibly();
            }
        }
    }

    /** "decided throttled": which kinds of slowing down somebody decided for the program, and which of them it gets. */
    private static String throttling(long pid) {
        NativeLibrary kernel = NativeLibrary.getInstance("kernel32");
        Pointer process = kernel.getFunction("OpenProcess", Function.ALT_CONVENTION).invokePointer(new Object[] {0x0400, 0, (int) pid});
        try (Memory state = new Memory(12)) {
            state.clear();
            state.setInt(0, 1);
            int ok = kernel.getFunction("GetProcessInformation", Function.ALT_CONVENTION).invokeInt(new Object[] {process, 4, state, 12});
            return ok == 0 ? "not told" : state.getInt(4) + " " + state.getInt(8);
        } finally {
            kernel.getFunction("CloseHandle", Function.ALT_CONVENTION).invokeInt(new Object[] {process});
        }
    }
}
