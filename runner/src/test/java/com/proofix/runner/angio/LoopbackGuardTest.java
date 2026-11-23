package com.proofix.runner.angio;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetAddress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LoopbackGuardTest {

    @ParameterizedTest
    @ValueSource(strings = {"http://localhost:8080", "http://127.0.0.1:8080", "http://[::1]:8080",
            "https://localhost", "HTTP://LOCALHOST:9000"})
    void loopbackTargetsAreAllowed(String url) throws Exception {
        assertEquals(url, LoopbackGuard.check(url).toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://example.com", "http://192.168.1.10:8080", "http://10.0.0.5", "http://0.0.0.0:8080",
            "http://127.0.0.1.nip.io:8080", "http://127.0.0.2", "http://localhost.example.com", "http://[::ffff:7f00:1]",
            "http://2130706433", "http://[fe80::1]"})
    void otherHostsAreRefused(String url) {
        AngioException e = assertThrows(AngioException.class, () -> LoopbackGuard.check(url));
        assertTrue(e.getMessage().startsWith("refused: load is only sent to this machine"), e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"ftp://localhost/x", "file:///etc/passwd", "localhost:8080", "//localhost"})
    void otherSchemesAreRefused(String url) {
        AngioException e = assertThrows(AngioException.class, () -> LoopbackGuard.check(url));
        assertTrue(e.getMessage().startsWith("refused:"), e.getMessage());
    }

    @Test
    void userInfoIsRefused() {
        AngioException e = assertThrows(AngioException.class, () -> LoopbackGuard.check("http://user@localhost:8080"));
        assertEquals("refused: the base URL must not contain user info", e.getMessage());
    }

    @Test
    void localhostThatResolvesElsewhereIsRefused() {
        // e.g. a hosts file entry pointing localhost at a LAN machine
        LoopbackGuard.Resolver evil = h -> new InetAddress[] {InetAddress.getByAddress(h, new byte[] {(byte) 192, (byte) 168, 1, 10})};
        AngioException e = assertThrows(AngioException.class, () -> LoopbackGuard.check("http://localhost:8080", evil));
        assertEquals("refused: localhost resolves to a non-loopback address", e.getMessage());
    }

    @Test
    void localhostWithOneNonLoopbackAddressIsRefused() {
        LoopbackGuard.Resolver mixed = h -> new InetAddress[] {InetAddress.getByAddress(h, new byte[] {127, 0, 0, 1}),
                InetAddress.getByAddress(h, new byte[] {10, 0, 0, 5})};
        assertThrows(AngioException.class, () -> LoopbackGuard.check("http://localhost:8080", mixed));
    }

    @Test
    void invalidUrlIsRefused() {
        assertThrows(AngioException.class, () -> LoopbackGuard.check("http://local host"));
    }
}
