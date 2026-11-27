package com.proofix.agent.settings;

import com.proofix.agent.BookingsMap;
import com.proofix.agent.TestMap;
import com.proofix.agent.app.AppController;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The allow-list of settings an experiment may change, and how the pool size reaches the app. */
class SettingsTest {

    @TempDir
    Path tmp;

    @Test
    void theAllowList() {
        assertEquals(List.of("database connection pool size", "request thread count", "request timeouts"), Settings.names());
        assertTrue(Settings.byName(" Database Connection Pool Size ").measurable());
        assertFalse(Settings.byName("request thread count").measurable());
        assertEquals("DevBuddy does not measure the server's request queue yet.", Settings.byName("request thread count").reason());
        assertEquals("timeouts change errors, not speed; DevBuddy cannot compare them yet.", Settings.byName("request timeouts").reason());
        assertNull(Settings.byName("heap size"));
        assertTrue(Settings.byName(Settings.POOL).mentions().matcher("increase the connection pool").find());
        assertTrue(Settings.byName(Settings.THREADS).mentions().matcher("more threads").find());
        assertTrue(Settings.byName(Settings.TIMEOUTS).mentions().matcher("a longer time-out").find());
    }

    @Test
    void thePlaceholderTakesTheValueForEveryStart() throws Exception {
        Path graph = TestMap.write(tmp.resolve("map.rl"));
        Settings.Pool p = Settings.pool(graph, List.of("pool_size"));
        assertEquals(new Settings.Pool(10, false, Settings.How.PLACEHOLDER), p);
        assertEquals(new AppController.Start(Map.of("pool_size", "10"), Map.of()), p.normal(), "normal starts and the restore");
        assertEquals(new AppController.Start(Map.of("pool_size", "50"), Map.of()), p.with(50));
    }

    @Test
    void withoutThePlaceholderAHikariPoolGetsTheEnvironmentVariableForTheExperimentOnly() throws Exception {
        Path graph = BookingsMap.write(tmp.resolve("bookings.rl"));
        Settings.Pool p = Settings.pool(graph, List.of());
        assertEquals(new Settings.Pool(20, false, Settings.How.ENV), p);
        assertEquals(AppController.Start.PLAIN, p.normal(), "the app's own config otherwise");
        assertEquals(new AppController.Start(Map.of(), Map.of("SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE", "100")), p.with(100));
    }

    @Test
    void otherwiseDevBuddyDoesNotKnowHowAndSaysSo() {
        Settings.Pool p = Settings.pool(List.of(Map.of("key", "ConnectionPool:Other", "kind", "Other", "maxSize", 8)), List.of());
        assertEquals(new Settings.Pool(8, false, Settings.How.UNKNOWN), p);
        assertEquals("DevBuddy does not know how to set the pool size for this app; add {pool_size} to your --app-start command.",
                Settings.UNKNOWN_HOW);
        assertThrows(IllegalStateException.class, () -> p.with(16));
        assertEquals(new Settings.Pool(10, true, Settings.How.UNKNOWN), Settings.pool(List.of(), List.of()), "no pool on the map");
    }

    @Test
    void anUnknownSizeIsAssumedToBeTenAndSaidSo() {
        Settings.Pool p = Settings.pool(List.of(Map.of("key", "ConnectionPool:HikariCP", "kind", "HikariCP")), List.of("pool_size"));
        assertEquals(new Settings.Pool(10, true, Settings.How.PLACEHOLDER), p);
    }

    @Test
    void theAllowedRange() {
        Settings.Pool ten = new Settings.Pool(10, false, Settings.How.PLACEHOLDER);
        assertNull(ten.rangeProblem(50));
        assertNull(ten.rangeProblem(1));
        assertEquals("the database connection pool size must be 1 to 50 (at most 5 times the current 10, and at most 100)",
                ten.rangeProblem(51));
        assertEquals("the database connection pool size must be 1 to 50 (at most 5 times the current 10, and at most 100)",
                ten.rangeProblem(0));
        assertEquals("the database connection pool size is already 10", ten.rangeProblem(10));
        Settings.Pool forty = new Settings.Pool(40, false, Settings.How.ENV);
        assertNull(forty.rangeProblem(100));
        assertEquals("the database connection pool size must be 1 to 100 (at most 5 times the current 40, and at most 100)",
                forty.rangeProblem(101));
    }
}
