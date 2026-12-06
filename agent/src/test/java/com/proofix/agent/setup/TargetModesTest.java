package com.proofix.agent.setup;

import com.proofix.runner.angio.AngioException;
import com.proofix.runner.angio.RemoteHostCheck;
import com.proofix.runner.angio.VerifiedTarget;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TargetModesTest {

    @TempDir
    Path tmp;

    static DevBuddyConfig cfg(String target) throws Exception {
        return DevBuddyConfig.parse("target: " + target + "\nstart: {jar: a.jar}\nready: {healthUrl: /health}\n");
    }

    @Test
    void localAndAttachGoToThisMachineOnly() throws Exception {
        RemoteHostCheck check = new RemoteHostCheck(tmp);
        assertEquals(VerifiedTarget.Kind.LOOPBACK, TargetModes.target(cfg("{mode: local, appDir: a, port: 9090}"), check, false).kind());
        VerifiedTarget t = TargetModes.target(cfg("{mode: attach, port: 9090, managementPort: 9091}"), check, false);
        assertEquals("http://localhost:9090", t.base().toString());
        assertEquals("http://localhost:9091", TargetModes.management(cfg("{mode: attach, port: 9090, managementPort: 9091}"), t).base().toString());
    }

    @Test
    void remoteIsRefusedWithoutVerification() throws Exception {
        DevBuddyConfig c = cfg("{mode: remote, url: 'https://staging.example.com'}");
        String why = assertThrows(AngioException.class, () -> TargetModes.target(c, new RemoteHostCheck(tmp), true)).getMessage();
        assertTrue(why.contains("verify-host"), why);
    }

    @Test
    void experimentsOnlyInLocalMode() {
        assertNull(TargetModes.experimentsRefusal(DevBuddyConfig.Mode.LOCAL));
        assertTrue(TargetModes.experimentsRefusal(DevBuddyConfig.Mode.ATTACH).contains("never restarts"));
        assertTrue(TargetModes.experimentsRefusal(DevBuddyConfig.Mode.REMOTE).contains("remote mode"));
    }

    @Test
    void verifyHostShowsTheSameTokenAndWhereToPutIt() {
        RemoteHostCheck check = new RemoteHostCheck(tmp);
        ByteArrayOutputStream o1 = new ByteArrayOutputStream();
        ByteArrayOutputStream o2 = new ByteArrayOutputStream();
        assertEquals(0, VerifyHostCommand.run(new String[]{"verify-host", "https://staging.example.com"}, check, new PrintStream(o1), System.err));
        assertEquals(0, VerifyHostCommand.run(new String[]{"verify-host", "https://staging.example.com/"}, check, new PrintStream(o2), System.err));
        assertTrue(o1.toString().contains("https://staging.example.com/.well-known/devbuddy-verify.txt"));
        assertEquals(o1.toString(), o2.toString());
        assertEquals(2, VerifyHostCommand.run(new String[]{"verify-host", "http://staging.example.com"}, check, System.out, new PrintStream(new ByteArrayOutputStream())));
    }
}
