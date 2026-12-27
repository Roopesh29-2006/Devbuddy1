package com.proofix.agent.app;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Which container is the app's. Starting and stopping with a stand-in for Docker: {@code DockerStopTest}. */
class DockerAppTest {

    private static final String A = "a".repeat(64);
    private static final String B = "b".repeat(64);

    @Test
    void theContainerThatPublishesTheAppsPort() {
        String ps = B + "\t0.0.0.0:5432->5432/tcp, [::]:5432->5432/tcp\n" + A + "\t127.0.0.1:5077->80/tcp\n" + "c".repeat(64) + "\t8080/tcp\n";
        assertEquals(A, DockerApp.publishes(ps, 5077));
        assertEquals(B, DockerApp.publishes(ps, 5432));
        assertNull(DockerApp.publishes(ps, 80), "a port inside the container");
        assertNull(DockerApp.publishes(ps, 8080), "not published");
        assertNull(DockerApp.publishes(ps, 507));
        assertEquals(A, DockerApp.publishes(A + "\t0.0.0.0:8000-8010->8000-8010/tcp\n", 8005));
        assertNull(DockerApp.publishes(A + "\t127.0.0.1:80->80/tcp\n" + B + "\t127.0.0.2:80->80/tcp\n", 80), "two of them: not known which");
        assertNull(DockerApp.publishes("error during connect: is Docker running?", 5077));
    }

    @Test
    void onlyADockerCommandIsAsked() {
        assertEquals("docker", DockerApp.program("C:\\Program Files\\Docker\\docker.exe"));
        assertEquals("podman", DockerApp.program("/usr/bin/podman"));
        assertEquals("docker", DockerApp.program("docker-compose"));
        assertNull(DockerApp.program("java"));
        assertNull(DockerApp.program("my-docker-tool"));
        assertNull(DockerApp.of(List.of("java", "-jar", "app.jar"), ProcessHandle.current(), 1, java.util.Map.of()));
    }
}
