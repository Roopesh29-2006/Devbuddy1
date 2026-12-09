package com.proofix.agent.settings;

import com.proofix.agent.app.AppController;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Unit tests for {@link ExperimentKnobs}: preset catalog, validation, stack env mapping, and outbound fault hook. */
class ExperimentKnobsTest {

    @Test
    void catalogIncludesAllFourKnobsAndResolvesAliases() {
        assertEquals(4, ExperimentKnobs.all().size());
        assertEquals(ExperimentKnobs.KnobKind.DB_POOL_SIZE, ExperimentKnobs.byId("pool").kind());
        assertEquals(ExperimentKnobs.KnobKind.SERVER_THREAD_POOL, ExperimentKnobs.byId("server thread pool size").kind());
        assertEquals(ExperimentKnobs.KnobKind.SERVER_THREAD_POOL, ExperimentKnobs.byId("threads").kind());
        assertEquals(ExperimentKnobs.KnobKind.REQUEST_DB_TIMEOUT, ExperimentKnobs.byId("timeout").kind());
        assertEquals(ExperimentKnobs.KnobKind.OUTBOUND_LATENCY_SIM, ExperimentKnobs.byId("outbound").kind());
        assertNull(ExperimentKnobs.byId("unknown_knob"));
        assertEquals(4, ExperimentKnobs.catalogJson().size());
    }

    @Test
    void buildsAppStartWithPlaceholdersAndJavaEnvVars() {
        ExperimentKnobs.OutboundFaultConfig fault = new ExperimentKnobs.OutboundFaultConfig(true, 400, 50, 0.05, "api.partner.example");
        ExperimentKnobs.ExperimentProfile profile = new ExperimentKnobs.ExperimentProfile(
                Map.of(
                        ExperimentKnobs.KnobKind.DB_POOL_SIZE, 50,
                        ExperimentKnobs.KnobKind.SERVER_THREAD_POOL, 300,
                        ExperimentKnobs.KnobKind.REQUEST_DB_TIMEOUT, 2500),
                fault);

        assertEquals(List.of(), profile.validateAll());

        AppController.Start start = profile.toAppStart(List.of("pool_size"), "java");
        assertEquals(Map.of("pool_size", "50"), start.placeholders());
        assertEquals("300", start.env().get("SERVER_TOMCAT_THREADS_MAX"));
        assertEquals("2500", start.env().get("SPRING_DATASOURCE_HIKARI_CONNECTION_TIMEOUT"));
        assertEquals("2500", start.env().get("SERVER_TOMCAT_CONNECTION_TIMEOUT"));
        assertEquals("400", start.env().get(ExperimentKnobs.ENV_OUTBOUND_DELAY_MS));
        assertEquals("50", start.env().get(ExperimentKnobs.ENV_OUTBOUND_JITTER_MS));
        assertEquals("0.0500", start.env().get(ExperimentKnobs.ENV_OUTBOUND_ERROR_RATE));
        assertEquals("api.partner.example", start.env().get(ExperimentKnobs.ENV_OUTBOUND_HOST));
    }

    @Test
    void mapsStackSpecificEnvVarsForPythonNodeAndGo() {
        ExperimentKnobs.ExperimentProfile profile = new ExperimentKnobs.ExperimentProfile(
                Map.of(ExperimentKnobs.KnobKind.SERVER_THREAD_POOL, 8),
                ExperimentKnobs.OutboundFaultConfig.DISABLED);

        assertEquals("8", profile.toAppStart(List.of(), "python").env().get("UVICORN_WORKERS"));
        assertEquals("8", profile.toAppStart(List.of(), "node").env().get("UV_THREADPOOL_SIZE"));
        assertEquals("8", profile.toAppStart(List.of(), "go").env().get("GOMAXPROCS"));
    }

    @Test
    void validatesBoundsAndOutboundFaultSampling() {
        ExperimentKnobs.ExperimentProfile bad = new ExperimentKnobs.ExperimentProfile(
                Map.of(ExperimentKnobs.KnobKind.SERVER_THREAD_POOL, 5000),
                ExperimentKnobs.OutboundFaultConfig.DISABLED);
        assertFalse(bad.validateAll().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> bad.toAppStart(List.of(), "java"));

        ExperimentKnobs.OutboundFaultConfig fault = new ExperimentKnobs.OutboundFaultConfig(true, 200, 40, 0.5, "*");
        Random rng = new Random(12345L);
        int delay = fault.sampleDelayMs(rng);
        assertTrue(delay >= 160 && delay <= 240, "delay within jitter bounds: " + delay);
        assertNotNull(fault.toJson().get("env"));
    }
}
