package com.proofix.runner.config.gradle;

import com.proofix.runner.facts.model.FactStatus;
import com.proofix.runner.testutil.ConfigHarness;
import com.proofix.runner.testutil.ConfigHarness.Run;
import com.proofix.runner.testutil.Fixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Gradle (Groovy and Kotlin DSL) modules get the same config and endpoint facts as Maven ones. */
class GradleFactsTest {

    @TempDir
    Path tmp;

    private static final String CONTROLLER = """
            package com.acme;
            import org.springframework.web.bind.annotation.*;
            @RestController
            @RequestMapping("/items")
            public class ItemController {
                @GetMapping("/{id}") public String one(@PathVariable long id) { return ""; }
            }
            """;

    @Test
    void groovyBuildWithActuatorPortAndProfiles() {
        Path r = tmp.resolve("g");
        Fixtures.write(r, "build.gradle", """
                plugins {
                    id 'java'
                    id 'org.springframework.boot' version '3.3.4'
                }
                java { toolchain { languageVersion = JavaLanguageVersion.of(17) } }
                dependencies {
                    implementation 'org.springframework.boot:spring-boot-starter-web'
                    implementation 'org.springframework.boot:spring-boot-starter-actuator'
                    runtimeOnly 'org.postgresql:postgresql'
                    testImplementation 'org.springframework.boot:spring-boot-starter-test'
                }
                """);
        Fixtures.write(r, "src/main/resources/application.properties", "server.port=9091\n");
        Fixtures.write(r, "src/main/resources/application-prod.yml", "server:\n  port: 8443\n");
        Fixtures.write(r, "src/main/java/com/acme/ItemController.java", CONTROLLER);
        Run run = ConfigHarness.run(r);
        assertEquals("3.3.4", run.one(".", "spring.boot.version").value());
        assertEquals("17", run.one(".", "java.version").value());
        assertEquals(".", run.one(".", "app.module").value());
        assertTrue(run.values(".", "dependency").contains("org.springframework.boot:spring-boot-starter-actuator"));
        assertFalse(run.values(".", "dependency").contains("org.springframework.boot:spring-boot-starter-test"));
        assertTrue(run.values(".", "service").contains("POSTGRESQL"));
        assertEquals("9091", run.one(".", "server.port", "default").value());
        assertEquals("8443", run.one(".", "server.port", "prod").value());
        assertEquals("/items/{id}", run.endpoint("GET", "/items/{id}").path());
    }

    @Test
    void kotlinBuildWithMainClassAndNoVersion() {
        Path r = tmp.resolve("k");
        Fixtures.write(r, "build.gradle.kts", """
                plugins {
                    id("org.springframework.boot")
                    java
                }
                java { sourceCompatibility = JavaVersion.VERSION_21 }
                springBoot { mainClass.set("com.acme.Main") }
                dependencies {
                    implementation("org.springframework.boot:spring-boot-starter-web")
                }
                """);
        Fixtures.write(r, "src/main/java/com/acme/ItemController.java", CONTROLLER);
        Run run = ConfigHarness.run(r);
        assertEquals(FactStatus.UNRESOLVED, run.one(".", "spring.boot.version").status());
        assertEquals("21", run.one(".", "java.version").value());
        assertTrue(run.values(".", "entry.mainClass").contains("com.acme.Main"));
        assertEquals(1, run.endpoints("GET", "/items/{id}").size());
    }

    @Test
    void mavenWinsWhenAModuleHasBoth() {
        Path r = tmp.resolve("both");
        Fixtures.write(r, "pom.xml", """
                <project><parent><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-parent</artifactId>
                <version>3.2.0</version><relativePath/></parent><artifactId>x</artifactId>
                <build><plugins><plugin><groupId>org.springframework.boot</groupId><artifactId>spring-boot-maven-plugin</artifactId></plugin></plugins></build>
                </project>
                """);
        Fixtures.write(r, "build.gradle", "plugins { id 'org.springframework.boot' version '9.9.9' }\n");
        Run run = ConfigHarness.run(r);
        assertEquals("3.2.0", run.one(".", "spring.boot.version").value());
    }
}
