package com.proofix.agent.ui;

import com.proofix.agent.ui.Power.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/** A result measured on battery says so; an unknown answer never warns. */
class PowerTest {

    @TempDir
    Path dir;

    @Test
    void theNote() {
        assertNull(Power.note(Source.MAINS, Source.MAINS));
        assertNull(Power.note(Source.UNKNOWN, Source.UNKNOWN));
        assertNull(Power.note(Source.MAINS, Source.UNKNOWN));
        assertEquals(Power.ON_BATTERY, Power.note(Source.BATTERY, Source.BATTERY));
        assertEquals(Power.ON_BATTERY, Power.note(Source.UNKNOWN, Source.BATTERY));
        assertEquals(Power.CHANGED, Power.note(Source.MAINS, Source.BATTERY));
        assertEquals(Power.CHANGED, Power.note(Source.BATTERY, Source.MAINS));
    }

    @Test
    void theNoteIsAddedAndTheVerdictStays() {
        Map<String, Object> r = Map.of("result", "HELPED", "lines", List.of("a"));
        assertEquals(r, UiWorkbench.withPower(r, null));
        assertEquals(Map.of("result", "HELPED", "lines", List.of("a", Power.ON_BATTERY)), UiWorkbench.withPower(r, Power.ON_BATTERY));
    }

    @Test
    void whatEachSystemSays() throws Exception {
        assertEquals(Source.BATTERY, Power.windows("Offline\r\n"));
        assertEquals(Source.MAINS, Power.windows("Online\r\n"));
        assertEquals(Source.UNKNOWN, Power.windows("Add-Type : not allowed"));
        assertEquals(Source.BATTERY, Power.mac("Now drawing from 'Battery Power'\n"));
        assertEquals(Source.MAINS, Power.mac("Now drawing from 'AC Power'\n"));
        assertEquals(Source.UNKNOWN, Power.linux(dir.resolve("none")));
        supply("mouse", "Battery", "Discharging", "Device");
        assertEquals(Source.UNKNOWN, Power.linux(dir));
        supply("BAT0", "Battery", "Charging", "");
        assertEquals(Source.MAINS, Power.linux(dir));
        supply("BAT0", "Battery", "Discharging", "");
        assertEquals(Source.BATTERY, Power.linux(dir));
        assertNotNull(Power.now(), "this computer: any answer, but no failure");
    }

    private void supply(String name, String type, String status, String scope) throws Exception {
        Path p = Files.createDirectories(dir.resolve(name));
        Files.writeString(p.resolve("type"), type + "\n");
        Files.writeString(p.resolve("status"), status + "\n");
        if (!scope.isEmpty()) Files.writeString(p.resolve("scope"), scope + "\n");
    }
}
