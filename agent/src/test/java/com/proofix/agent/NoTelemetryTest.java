package com.proofix.agent;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.Span;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * ADK reports through the OpenTelemetry API only. Without the SDK autoconfigure module on the
 * classpath nothing is ever exported: the global tracer makes no-op spans (no network but the
 * model API).
 */
class NoTelemetryTest {

    @Test
    void theGlobalTracerIsANoOp() {
        Span span = GlobalOpenTelemetry.get().getTracer("adk-check").spanBuilder("x").startSpan();
        assertFalse(span.getSpanContext().isValid(), "a real tracer would make a valid span");
        span.end();
    }

    @Test
    void theAutoconfigureModuleIsNotOnTheClasspath() {
        assertThrows(ClassNotFoundException.class,
                () -> Class.forName("io.opentelemetry.sdk.autoconfigure.AutoConfiguredOpenTelemetrySdk"));
    }
}
