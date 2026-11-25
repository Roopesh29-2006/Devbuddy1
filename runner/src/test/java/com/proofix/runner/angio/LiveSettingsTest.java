package com.proofix.runner.angio;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LiveSettingsTest {

    @TempDir
    Path live;

    private void demo(String json) throws Exception {
        Files.writeString(live.resolve(LiveSettings.DEMO_START), json);
    }

    @Test
    void nothingWrittenMeansTheAssumedDefaultAndAnUnknownPool() {
        LiveSettings.Runtime r = LiveSettings.read(live);
        assertEquals(0.02, r.sampleRatio());
        assertEquals("assumed default", r.sampleSource());
        assertNull(r.poolSize());
        assertEquals("unknown", r.poolSizeSource());
        assertTrue(r.warnings().isEmpty());
    }

    @Test
    void aimsSettingsAreUsedWithoutTheStartScript() throws Exception {
        Files.writeString(live.resolve(LiveSettings.AGENT_SETTINGS), LiveSettings.agentSettingsJson(0.25));
        LiveSettings.Runtime r = LiveSettings.read(live);
        assertEquals(0.25, r.sampleRatio());
        assertEquals("aim", r.sampleSource());
        assertEquals("unknown", r.poolSizeSource());
    }

    @Test
    void noOverrideAtStartIsSaidAsSuchNotAsANumber() throws Exception {
        demo("{\"db\":\"h2\",\"sampleRatio\":0.02,\"poolSizeOverride\":null,\"poolEnvOverride\":false}");
        LiveSettings.Runtime r = LiveSettings.read(live);
        assertNull(r.poolSize());
        assertEquals("not overridden at start", r.poolSizeSource());
        assertEquals("h2", r.db());
    }

    @Test
    void anEnvironmentOverrideMakesThePoolSizeUnknown() throws Exception {
        demo("{\"db\":\"postgres\",\"sampleRatio\":0.1,\"poolSizeOverride\":null,\"poolEnvOverride\":true}");
        assertEquals("unknown", LiveSettings.read(live).poolSizeSource());
    }

    @Test
    void badValuesAreIgnoredWithAWarningNeverGuessed() throws Exception {
        demo("{\"db\":\"oracle\",\"sampleRatio\":5,\"poolSizeOverride\":\"fifty\",\"poolEnvOverride\":false}");
        LiveSettings.Runtime r = LiveSettings.read(live);
        assertEquals(0.02, r.sampleRatio());
        assertEquals("assumed default", r.sampleSource());
        assertNull(r.poolSize());
        assertEquals("unknown", r.poolSizeSource());
        assertNull(r.db());
        assertEquals(2, r.warnings().size(), r.warnings().toString());
        demo("{\"poolSizeOverride\":500}");
        assertEquals("unknown", LiveSettings.read(live).poolSizeSource(), "above the cap");
        demo("[1,2]");
        assertEquals("unknown", LiveSettings.read(live).poolSizeSource());
        demo("not json");
        assertEquals("unknown", LiveSettings.read(live).poolSizeSource());
    }
}
