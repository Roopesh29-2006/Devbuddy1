package com.proofix.agent;

import com.proofix.agent.app.TracingAgent;
import com.proofix.agent.setup.Commands;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The zip's files (packaging/, tools/package/make-zip.ps1) agree with the code: the agent sits where
 * {@link TracingAgent} looks, the README's commands exist, the agent is checked before it is packaged, and the files
 * hold no absolute paths or secrets.
 */
class PackageFilesTest {

    static final Path REPO = Path.of("..").toAbsolutePath().normalize();

    static String read(String rel) throws Exception {
        return Files.readString(REPO.resolve(rel));
    }

    @Test
    void theAgentGoesWhereDevBuddyLooksForIt() throws Exception {
        String script = read("tools/package/make-zip.ps1");
        assertTrue(script.contains("'" + TracingAgent.PACKAGED.replace('/', '\\') + "'"), "make-zip puts the agent at " + TracingAgent.PACKAGED);
        assertTrue(script.contains("devbuddy-agent.jar"));
        assertTrue(script.contains("refusing to package it"), "the pinned SHA-256 and size are checked before packaging");
        assertTrue(read("packaging/devbuddy.cmd").contains("%~dp0devbuddy-agent.jar"));
        assertTrue(read("packaging/devbuddy").contains("$(dirname \"$0\")/devbuddy-agent.jar"));
    }

    @Test
    void everyCommandTheReadmeNamesExists() throws Exception {
        String readme = read("packaging/README.txt");
        Matcher m = Pattern.compile("(?m)^\\s+(?:\\d\\. )?devbuddy ([a-z-]+)").matcher(readme);
        int n = 0;
        while (m.find()) {
            n++;
            assertTrue(Commands.USAGE.contains("devbuddy " + m.group(1)), "README names devbuddy " + m.group(1));
        }
        assertTrue(n >= 4, "README walks through doctor, init and test");
        for (String step : List.of("devbuddy doctor", "devbuddy init", "devbuddy test", "lib/opentelemetry-javaagent.jar")) {
            assertTrue(readme.contains(step), step);
        }
    }

    @Test
    void thePackageFilesHoldNoAbsolutePathsOrSecrets() throws Exception {
        Pattern bad = Pattern.compile("(?i)[a-z]:\\\\(users|dev)|/home/|/Users/|api_key\\s*=|password\\s*[:=]\\s*\\S");
        for (String f : List.of("packaging/README.txt", "packaging/devbuddy.cmd", "packaging/devbuddy", "tools/package/make-zip.ps1")) {
            assertFalse(bad.matcher(read(f)).find(), f);
        }
    }
}
