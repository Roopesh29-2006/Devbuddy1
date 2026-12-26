package com.proofix.agent.polyglot;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A page that only redirects isn't broken: its real address is tested, inside the person's app only. */
class MovedTest {

    HttpServer app;
    String base;
    final Map<String, String> to = new ConcurrentHashMap<>();
    final Set<String> asked = ConcurrentHashMap.newKeySet();

    @BeforeEach
    void start() throws Exception {
        app = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 16);
        app.createContext("/", x -> {
            String path = x.getRequestURI().getPath();
            asked.add(path);
            if (to.containsKey(path)) x.getResponseHeaders().add("Location", to.get(path));
            x.sendResponseHeaders(to.containsKey(path) ? 307 : 200, -1);
            x.close();
        });
        app.start();
        base = "http://127.0.0.1:" + app.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        app.stop(0);
    }

    @Test
    void theRealAddressIsFound() {
        to.put("/topic/7", base + "/topic/7/hello?lang=en");
        assertEquals("/topic/7/hello", Moved.follow(base, "/topic/7").path());
        assertNull(Moved.follow(base, "/plain").path());
        assertNull(Moved.follow(base, "/plain").why());
    }

    /** "/x/delete" to "/x/delete/" is the page the person said yes to; any other page that acts stays closed. */
    @Test
    void anAllowedPageMayGetItsSlashButLeadNowhereElse() {
        to.put("/x/delete", "/x/delete/");
        assertEquals("/x/delete/", Moved.follow(base, "/x/delete").path());
        to.put("/x/delete", "/y/delete/");
        assertTrue(Moved.follow(base, "/x/delete").why().contains("may change something"));
        assertFalse(asked.contains("/y/delete/"), asked.toString());
    }

    @Test
    void itStaysInTheAppAndNeverDoesAnything() {
        to.put("/out", "https://example.com/x");
        to.put("/other", "http://127.0.0.1:1/x");
        to.put("/bye", "/logout");
        to.put("/mine", "/login?next=/mine");
        to.put("/round", "/round2");
        to.put("/round2", "/round");
        assertTrue(Moved.follow(base, "/out").why().contains("example.com"));
        assertTrue(Moved.follow(base, "/other").why().contains("nothing to test"));
        assertTrue(Moved.follow(base, "/bye").why().contains("may change something"));
        assertEquals(LoginGate.ONE, Moved.follow(base, "/mine").why());
        assertTrue(Moved.follow(base, "/round").why().contains("keeps sending"));
        assertFalse(asked.contains("/logout") || asked.contains("/login"), asked.toString());
    }
}
