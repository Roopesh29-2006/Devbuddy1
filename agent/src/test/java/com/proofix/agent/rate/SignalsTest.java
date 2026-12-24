package com.proofix.agent.rate;

import com.proofix.runner.angio.RequestAuth;
import com.proofix.runner.angio.VerifiedTarget;
import com.sun.net.httpserver.HttpServer;
import jdk.jfr.Recording;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Metrics are read per level and dropped when missing; a flight recording is summed up. */
class SignalsTest {

    @TempDir
    Path dir;

    @Test
    void actuatorBaseFollowsTheHealthPage() {
        assertEquals("/actuator", MetricsSampler.actuatorBase("/actuator/health"));
        assertEquals("/manage", MetricsSampler.actuatorBase("/manage/health/liveness"));
        assertEquals("/actuator", MetricsSampler.actuatorBase("/"));
    }

    @Test
    void metricsAreTaggedByLevelAndMissingOnesDropped() throws Exception {
        HttpServer s = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 50);
        s.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        s.createContext("/actuator/metrics/", x -> {
            String name = x.getRequestURI().getPath().substring("/actuator/metrics/".length());
            String body = switch (name) {
                case "hikaricp.connections.pending" -> "{\"name\":\"" + name + "\",\"measurements\":[{\"statistic\":\"VALUE\",\"value\":4.0}]}";
                case "jvm.gc.pause" -> "{\"measurements\":[{\"statistic\":\"COUNT\",\"value\":3},{\"statistic\":\"MAX\",\"value\":0.25}]}";
                default -> null;
            };
            byte[] b = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(body == null ? 404 : 200, body == null ? -1 : b.length);
            if (body != null) x.getResponseBody().write(b);
            x.close();
        });
        s.start();
        try {
            MetricsSampler m = new MetricsSampler(VerifiedTarget.loopback("http://127.0.0.1:" + s.getAddress().getPort()), "/actuator",
                    RequestAuth.none(), Duration.ofSeconds(1));
            m.levelStarts(0, 10, Duration.ofSeconds(5));
            m.sampleOnce();
            m.levelStarts(1, 20, Duration.ofSeconds(5));
            m.sampleOnce();
            Signals.Metrics r = m.finish();
            assertNull(r.whyMissing());
            assertEquals(2, r.series().size(), r.series().keySet().toString());
            assertEquals(4.0, r.series().get("hikaricp.connections.pending").maxIn(1));
            assertEquals(250.0, r.series().get("jvm.gc.pause").maxIn(0));
        } finally {
            s.stop(0);
        }
    }

    @Test
    void noMetricsSaysWhy() throws Exception {
        MetricsSampler m = new MetricsSampler(VerifiedTarget.loopback("http://127.0.0.1:1"), "/actuator", RequestAuth.none(), Duration.ofSeconds(1));
        m.sampleOnce();
        Signals.Metrics r = m.finish();
        assertTrue(r.series().isEmpty());
        assertTrue(r.whyMissing().contains("could not be read"), r.whyMissing());
    }

    static final Object LOCK = new Object();

    @Test
    void aRecordingIsSummedUp() throws Exception {
        Path file = dir.resolve("r.jfr");
        try (Recording rec = new Recording()) {
            rec.enable("jdk.JavaMonitorEnter").withThreshold(Duration.ofMillis(1));
            rec.enable("jdk.GarbageCollection");
            rec.enable("jdk.CPULoad").withPeriod(Duration.ofMillis(100));
            rec.start();
            CountDownLatch held = new CountDownLatch(1);
            Thread holder = Thread.ofPlatform().start(() -> {
                synchronized (LOCK) {
                    held.countDown();
                    try {
                        Thread.sleep(150);
                    } catch (InterruptedException ignored) {
                    }
                }
            });
            assertTrue(held.await(30, TimeUnit.SECONDS), "the other thread has the lock");
            synchronized (LOCK) {
                // Only the wait to get in counts. Joining the holder in here could wait forever.
            }
            holder.join();
            System.gc();
            Thread.sleep(300);
            rec.stop();
            rec.dump(file);
        }
        Signals.Jfr j = JfrSummary.read(file, null, null);
        assertTrue(j.lockWaits() >= 1, "lock waits " + j.lockWaits());
        assertTrue(j.lockWaitTotalMs() >= 50, "lock ms " + j.lockWaitTotalMs());
        assertEquals("java.lang.Object", j.topLocks().get(0).name());
        assertTrue(j.gcPauses() >= 1);
        assertTrue(j.recordedSeconds() > 0);
        assertNotNull(j.hotMethods());
        assertTrue(JfrSummary.dump(-1, file, Duration.ofSeconds(1)).contains("not known"));
    }
}
