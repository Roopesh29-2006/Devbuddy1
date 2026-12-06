package com.proofix.agent.setup;

import com.proofix.runner.angio.AngioPaths;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code devbuddy doctor}: machine and config checks, each saying what to fix; env values are never printed. */
class DoctorCommandTest {

    @TempDir
    Path dir;

    static final String LOCAL = "target: {mode: local, appDir: app, port: 8080}\nstart: {jar: 'target/*.jar'}\n"
            + "ready: {healthUrl: /actuator/health}\n";

    DoctorCommand.Env env(int java, int cores, Map<String, String> environment, Path agent, boolean portBusy, boolean healthy) throws Exception {
        Path home = Files.createDirectories(dir.resolve("jdk/bin"));
        Files.writeString(home.resolve("jcmd.exe"), "x");
        Files.writeString(home.resolve("jcmd"), "x");
        return new DoctorCommand.Env(dir, new AngioPaths(dir.resolve("data")), java, dir.resolve("jdk"), cores, environment,
                p -> agent, u -> portBusy, u -> healthy);
    }

    static DoctorCommand.Check find(List<DoctorCommand.Check> cs, String what) {
        return cs.stream().filter(c -> c.what().equals(what)).findFirst().orElseThrow(() -> new AssertionError(what + " in " + cs));
    }

    @Test
    void aReadyLocalSetupPasses() throws Exception {
        Files.createDirectories(dir.resolve("app/target"));
        Files.writeString(dir.resolve("app/target/app.jar"), "x");
        Files.writeString(dir.resolve("devbuddy.yml"), LOCAL);
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        int code = DoctorCommand.run(new String[]{"doctor"}, env(21, 8, Map.of(), dir.resolve("agent.jar"), false, false),
                new PrintStream(o, true, StandardCharsets.UTF_8), new PrintStream(new ByteArrayOutputStream()));
        String s = o.toString(StandardCharsets.UTF_8);
        assertEquals(0, code, s);
        assertFalse(s.contains("FAIL") || s.contains("WARN"), s);
        assertTrue(s.contains("Ready to test."), s);
        assertFalse(s.contains(dir.toString()), "no absolute paths printed");
    }

    @Test
    void eachProblemSaysWhatToFix() throws Exception {
        Files.writeString(dir.resolve("devbuddy.yml"), LOCAL + "auth: {type: header, headerName: Authorization, headerValueEnv: APP_TOKEN}\n");
        List<DoctorCommand.Check> cs = DoctorCommand.checks(env(17, 2, Map.of(), null, true, false), null);
        assertEquals(DoctorCommand.Level.FAIL, find(cs, "Java").level());
        assertEquals(DoctorCommand.Level.WARN, find(cs, "Tracing agent").level());
        assertTrue(find(cs, "CPU").detail().contains("remote mode"));
        assertEquals(DoctorCommand.Level.FAIL, find(cs, "App folder").level());
        assertTrue(find(cs, "Port").detail().contains("in use"));
        assertTrue(find(cs, "Auth").detail().contains("APP_TOKEN is not set"));
        assertEquals(DoctorCommand.Level.OK, find(cs, "Data folder").level());
    }

    @Test
    void anEnvironmentValueIsNeverPrinted() throws Exception {
        Files.writeString(dir.resolve("devbuddy.yml"), LOCAL + "auth:\n  type: login-request\n  login: {method: POST, path: /login, "
                + "contentType: application/json, body: '{\"u\":\"${env:APP_USER}\",\"p\":\"${env:APP_PASS}\"}', tokenFrom: cookie}\n");
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        DoctorCommand.run(new String[]{"doctor"}, env(21, 8, Map.of("APP_USER", "alice-value", "APP_PASS", "hunter2-value"), null, false, false),
                new PrintStream(o, true, StandardCharsets.UTF_8), new PrintStream(new ByteArrayOutputStream()));
        String s = o.toString(StandardCharsets.UTF_8);
        assertTrue(s.contains("APP_USER is set") && s.contains("APP_PASS is set"), s);
        assertFalse(s.contains("alice-value") || s.contains("hunter2-value"), s);
    }

    @Test
    void attachModeChecksTheRunningAppAndABadConfigFails() throws Exception {
        Files.writeString(dir.resolve("a.yml"), "target: {mode: attach, port: 8080}\nready: {healthUrl: /actuator/health}\n");
        assertEquals(DoctorCommand.Level.FAIL, find(DoctorCommand.checks(env(21, 8, Map.of(), null, false, false), "a.yml"), "App").level());
        assertEquals(DoctorCommand.Level.OK, find(DoctorCommand.checks(env(21, 8, Map.of(), null, false, true), "a.yml"), "App").level());
        Files.writeString(dir.resolve("bad.yml"), "target: {mode: nowhere}\n");
        assertEquals(DoctorCommand.Level.FAIL, find(DoctorCommand.checks(env(21, 8, Map.of(), null, false, false), "bad.yml"), "Config").level());
        assertEquals(DoctorCommand.Level.FAIL, find(DoctorCommand.checks(env(21, 8, Map.of(), null, false, false), "missing.yml"), "Config").level());
        assertEquals(DoctorCommand.Level.WARN, find(DoctorCommand.checks(env(21, 8, Map.of(), null, false, false), null), "Config").level());
    }
}
