package com.proofix.runner;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The runner and ai.relatedb:relate share one Jackson. The runner pins 2.23.0 (the version Relate
 * is built against) through jackson-bom; a silent downgrade or a mixed set fails here.
 */
class DependencyVersionsTest {

    @Test
    void jacksonIsOneAlignedVersion() {
        assertEquals("2.23.0", com.fasterxml.jackson.databind.cfg.PackageVersion.VERSION.toString());
        assertEquals("2.23.0", com.fasterxml.jackson.core.json.PackageVersion.VERSION.toString());
    }

    @Test
    void jnaIsTheVersionRelateNeeds() {
        assertEquals("5.19.1", com.sun.jna.Native.VERSION);
    }
}
