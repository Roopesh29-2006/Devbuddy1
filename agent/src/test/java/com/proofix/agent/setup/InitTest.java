package com.proofix.agent.setup;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** devbuddy init on small fixture projects: Maven, Gradle, with and without Actuator, custom port, profiles. */
class InitTest {

    @TempDir
    Path tmp;

    static final String CONTROLLER = """
            package com.acme;
            import org.springframework.web.bind.annotation.*;
            @RestController
            public class AccountController {
                @GetMapping("/accounts/{accountId}") public String one(@PathVariable long accountId) { return ""; }
                @GetMapping("/accounts") public String all() { return ""; }
                @PostMapping("/accounts") public String add() { return ""; }
            }
            """;

    static final String MAIN = """
            package com.acme;
            import org.springframework.boot.autoconfigure.SpringBootApplication;
            @SpringBootApplication
            public class AcmeApplication { public static void main(String[] a) {} }
            """;

    static void write(Path root, String rel, String text) {
        try {
            Path p = root.resolve(rel);
            Files.createDirectories(p.getParent());
            Files.writeString(p, text);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    static String pom(boolean actuator) {
        return """
                <project><modelVersion>4.0.0</modelVersion>
                <parent><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-parent</artifactId>
                <version>3.4.1</version><relativePath/></parent>
                <groupId>com.acme</groupId><artifactId>acme</artifactId><version>1</version>
                <dependencies>
                <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-web</artifactId></dependency>
                """ + (actuator ? "<dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-actuator</artifactId></dependency>\n" : "")
                + """
                <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-data-jpa</artifactId></dependency>
                </dependencies>
                <build><plugins><plugin><groupId>org.springframework.boot</groupId><artifactId>spring-boot-maven-plugin</artifactId></plugin></plugins></build>
                </project>
                """;
    }

    Path mavenApp(boolean actuator, String props) {
        Path r = tmp.resolve("app");
        write(r, "pom.xml", pom(actuator));
        write(r, "mvnw", "#!/bin/sh\n");
        write(r, "mvnw.cmd", "@echo off\n");
        write(r, "src/main/java/com/acme/AcmeApplication.java", MAIN);
        write(r, "src/main/java/com/acme/AccountController.java", CONTROLLER);
        if (props != null) write(r, "src/main/resources/application.properties", props);
        return r;
    }

    @Test
    void mavenWithActuatorCustomPortAndProfile() throws Exception {
        Path r = mavenApp(true, "server.port=9090\n");
        write(r, "src/main/resources/application-prod.properties", "server.port=8443\nspring.datasource.url=jdbc:postgresql://db:5432/acme\n");
        InitDetector.Detected d = InitDetector.detect(r);
        assertEquals(InitDetector.BuildTool.MAVEN, d.buildTool());
        assertTrue(d.wrapper());
        assertEquals("3.4.1", d.bootVersion());
        assertEquals("com.acme.AcmeApplication", d.mainClass());
        assertEquals(9090, d.port());
        assertEquals("8443", d.ports().get("prod"));
        assertTrue(d.actuator());
        assertEquals("/actuator/health", d.healthPath());
        assertTrue(d.hasDatasource());
        assertEquals(3, d.endpoints().size());

        DevBuddyConfig c = DevBuddyConfig.parse(ConfigWriter.write(d, "../app", false));
        assertEquals(DevBuddyConfig.Mode.LOCAL, c.target().mode());
        assertEquals(9090, c.target().port());
        assertEquals("/actuator/health", c.ready().healthUrl());
        assertEquals("./mvnw test", c.test().command());
        assertEquals("target/*.jar", c.start().jar());
        assertTrue(c.start().jfr() && c.start().tracing() && c.start().exposeMetrics());
        assertEquals(100, c.load().targetUsers());
        assertEquals(10, c.load().targetRate());
        assertEquals(2000, c.load().maxRequestsPerSecond());
        assertTrue(c.pages().allowWrite().isEmpty());
    }

    @Test
    void mavenWithoutActuatorAsksForAHealthPage() throws Exception {
        Path r = mavenApp(false, null);
        InitDetector.Detected d = InitDetector.detect(r);
        assertFalse(d.actuator());
        assertNull(d.healthPath());
        assertEquals(8080, d.port());
        String yml = ConfigWriter.write(d, "app", true);
        assertTrue(yml.contains("No Actuator was found"));
        assertTrue(yml.contains("mvnw.cmd test"));
        DevBuddyConfig c = DevBuddyConfig.parse(yml);
        assertEquals("/", c.ready().healthUrl());
        assertFalse(c.start().exposeMetrics());
    }

    @Test
    void managementPortAndBasePathAreUsed() throws Exception {
        Path r = mavenApp(true, "management.server.port=9001\nmanagement.endpoints.web.base-path=/manage\n");
        InitDetector.Detected d = InitDetector.detect(r);
        assertEquals("9001", d.managementPort());
        assertEquals("/manage/health", d.healthPath());
        DevBuddyConfig c = DevBuddyConfig.parse(ConfigWriter.write(d, "app", false));
        assertEquals(9001, c.target().managementPort());
        assertEquals("http://localhost:9001", c.target().managementBaseUrl());
        assertEquals("http://localhost:8080", c.target().baseUrl());
    }

    @Test
    void gradleKotlinWithYamlPort() throws Exception {
        Path r = tmp.resolve("g");
        write(r, "build.gradle.kts", """
                plugins { id("org.springframework.boot") version "3.3.0"; java }
                dependencies {
                    implementation("org.springframework.boot:spring-boot-starter-web")
                    implementation("org.springframework.boot:spring-boot-starter-actuator")
                }
                """);
        write(r, "gradlew", "#!/bin/sh\n");
        write(r, "src/main/resources/application.yml", "server:\n  port: 7070\n");
        write(r, "src/main/java/com/acme/AcmeApplication.java", MAIN);
        write(r, "src/main/java/com/acme/AccountController.java", CONTROLLER);
        InitDetector.Detected d = InitDetector.detect(r);
        assertEquals(InitDetector.BuildTool.GRADLE, d.buildTool());
        assertTrue(d.wrapper());
        assertEquals("3.3.0", d.bootVersion());
        assertEquals(7070, d.port());
        assertTrue(d.actuator());
        DevBuddyConfig c = DevBuddyConfig.parse(ConfigWriter.write(d, "g", false));
        assertEquals("build/libs/*.jar", c.start().jar());
        assertEquals("./gradlew test", c.test().command());
        assertTrue(c.start().build().contains("bootJar"));
    }

    @Test
    void theCommandWritesNextToDevBuddyNotInTheRepo() throws Exception {
        Path r = mavenApp(true, null);
        Path work = Files.createDirectories(tmp.resolve("work"));
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        ByteArrayOutputStream e = new ByteArrayOutputStream();
        int code = InitCommand.run(new String[]{"init", "../app"}, work, new PrintStream(o), new PrintStream(e));
        assertEquals(0, code, e.toString());
        assertTrue(Files.isRegularFile(work.resolve("devbuddy.yml")));
        assertFalse(Files.exists(r.resolve("devbuddy.yml")));
        assertTrue(o.toString(StandardCharsets.UTF_8).contains("3 pages found"));
        // not twice without --force
        assertEquals(2, InitCommand.run(new String[]{"init", "../app"}, work, new PrintStream(o), new PrintStream(e)));
        // run from inside the repository: refused unless --out
        assertEquals(2, InitCommand.run(new String[]{"init", "."}, r, new PrintStream(o), new PrintStream(e)));
        assertFalse(Files.exists(r.resolve("devbuddy.yml")));
        assertEquals(0, InitCommand.run(new String[]{"init", ".", "--out", "devbuddy.yml"}, r, new PrintStream(o), new PrintStream(e)));
    }
}
