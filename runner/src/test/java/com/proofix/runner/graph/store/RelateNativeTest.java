package com.proofix.runner.graph.store;

import ai.relatedb.Database;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** [SEC] The Relate native is verified against pinned hashes and loaded only from the verified path. */
class RelateNativeTest {

    @TempDir
    Path tmp;

    @Test
    void pinsMatchEveryBundledNative() throws Exception {
        assertEquals(5, RelateNative.PINS.size());
        for (RelateNative.Pin pin : RelateNative.PINS.values()) {
            assertEquals(pin.sha256(), RelateNative.sha256(RelateNative.bundled(pin)), pin.key());
        }
    }

    @Test
    void pinsBelongToTheRelateVersionOnTheClasspath() throws Exception {
        assertEquals(RelateNative.RELATE_VERSION, RelateNative.bundledVersion());
    }

    @Test
    void relateLoadsExactlyTheVerifiedFile() throws Exception {
        Path lib = RelateNative.ensureVerified();
        Path dir = Path.of(System.getProperty(RelateNative.RELATE_CACHE_PROPERTY));
        assertTrue(lib.startsWith(dir.toAbsolutePath().normalize()));
        try (Database db = Database.open(":memory:"); Database.Connection c = db.connect()) {
            assertEquals(List.of(List.of(1L)), c.query("RETURN 1 AS one").rows());
        }
        // If Relate used another layout it would have extracted an unverified copy next to ours.
        try (Stream<Path> files = Files.walk(dir.resolve(RelateNative.RELATE_VERSION))) {
            assertEquals(List.of(lib), files.filter(Files::isRegularFile).map(p -> p.toAbsolutePath().normalize()).toList());
        }
    }

    @Test
    void tamperedCachedNativeIsReplacedBeforeLoading() throws Exception {
        RelateNative.Pin pin = RelateNative.PINS.get("linux-x64");
        Path lib = RelateNative.expectedPath(tmp.toAbsolutePath().normalize(), pin);
        Files.createDirectories(lib.getParent());
        Files.writeString(lib, "not the real library", StandardCharsets.UTF_8);
        Path out = RelateNative.verifyInto(tmp, pin);
        assertEquals(lib, out);
        assertEquals(pin.sha256(), RelateNative.sha256(out));
    }

    @Test
    void missingNativeIsWrittenWithThePinnedHash() throws Exception {
        RelateNative.Pin pin = RelateNative.PINS.get("darwin-arm64");
        Path out = RelateNative.verifyInto(tmp, pin);
        assertEquals(pin.sha256(), RelateNative.sha256(out));
        try (Stream<Path> s = Files.list(out.getParent())) {
            assertEquals(1, s.count(), "no temp file left behind");
        }
    }

    @Test
    void symlinkAtTheNativePathIsReplacedNotFollowed() throws Exception {
        RelateNative.Pin pin = RelateNative.PINS.get("linux-arm64");
        Path lib = RelateNative.expectedPath(tmp.toAbsolutePath().normalize(), pin);
        Files.createDirectories(lib.getParent());
        Path elsewhere = Files.writeString(tmp.resolve("elsewhere.bin"), "x");
        try {
            Files.createSymbolicLink(lib, elsewhere);
        } catch (IOException | UnsupportedOperationException e) {
            assumeTrue(false, "cannot create symlinks here");
        }
        Path out = RelateNative.verifyInto(tmp, pin);
        assertFalse(Files.isSymbolicLink(out));
        assertEquals(pin.sha256(), RelateNative.sha256(out));
        assertEquals("x", Files.readString(elsewhere), "the link target is untouched");
    }

    @Test
    void directoryAtTheNativePathIsRefused() throws Exception {
        RelateNative.Pin pin = RelateNative.PINS.get("darwin-x64");
        Files.createDirectories(RelateNative.expectedPath(tmp.toAbsolutePath().normalize(), pin));
        assertThrows(RelateNative.NativeException.class, () -> RelateNative.verifyInto(tmp, pin));
    }

    @Test
    void relateLibOverrideIsRefused() throws Exception {
        RelateNative.NativeException e = assertThrows(RelateNative.NativeException.class,
                () -> RelateNative.refuseOverride(Map.of("RELATE_LIB", "C:/evil.dll")::get));
        assertFalse(e.getMessage().contains("evil"));
        RelateNative.refuseOverride(Map.<String, String>of()::get);
        RelateNative.refuseOverride(Map.of("RELATE_LIB", "")::get);
    }

    @Test
    void platformKeys() {
        assertEquals("win32-x64", RelateNative.platformKey("Windows 11", "amd64"));
        assertEquals("linux-x64", RelateNative.platformKey("Linux", "x86_64"));
        assertEquals("linux-arm64", RelateNative.platformKey("Linux", "aarch64"));
        assertEquals("darwin-arm64", RelateNative.platformKey("Mac OS X", "aarch64"));
        assertEquals("darwin-x64", RelateNative.platformKey("Mac OS X", "x86_64"));
        assertNull(RelateNative.platformKey("Windows 11", "aarch64"));
        assertNull(RelateNative.platformKey("FreeBSD", "amd64"));
    }

    @Test
    void runnerOwnedDirectories() throws Exception {
        assertEquals(Path.of("C:/x/DevBuddy/relate-native"),
                RelateNative.runnerDir(Map.of("LOCALAPPDATA", "C:/x")::get, null, "C:/h", "Windows 11"));
        assertEquals(Path.of("/h/Library/Caches/DevBuddy/relate-native"),
                RelateNative.runnerDir(Map.<String, String>of()::get, null, "/h", "Mac OS X"));
        String xdg = tmp.toAbsolutePath().toString(); // absolute on every OS
        assertEquals(Path.of(xdg, "DevBuddy", "relate-native"),
                RelateNative.runnerDir(Map.of("XDG_CACHE_HOME", xdg)::get, null, "/h", "Linux"));
        assertEquals(Path.of("/h/.cache/DevBuddy/relate-native"),
                RelateNative.runnerDir(Map.of("XDG_CACHE_HOME", "relative")::get, null, "/h", "Linux"));
        assertEquals(Path.of("/p"), RelateNative.runnerDir(Map.<String, String>of()::get, "/p", "/h", "Linux"));
        assertThrows(RelateNative.NativeException.class,
                () -> RelateNative.runnerDir(Map.<String, String>of()::get, null, "C:/h", "Windows 11"));
    }
}
