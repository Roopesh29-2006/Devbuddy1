package com.proofix.runner.angio;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Remote mode: refused without the verify file or without the flag; accepted with both (a local https server). */
class RemoteHostCheckTest {

    @TempDir
    static Path certs;
    @TempDir
    Path store;

    static HttpsServer server;
    static SSLContext ssl;
    static final AtomicReference<String> published = new AtomicReference<>();
    static final AtomicReference<Integer> status = new AtomicReference<>(200);
    static String url;

    @BeforeAll
    static void start() throws Exception {
        Path ks = certs.resolve("ks.p12");
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        Process p = new ProcessBuilder(keytool, "-genkeypair", "-alias", "t", "-keyalg", "RSA", "-keysize", "2048",
                "-dname", "CN=localhost", "-ext", "SAN=dns:localhost,ip:127.0.0.1", "-validity", "2",
                "-storetype", "PKCS12", "-keystore", ks.toString(), "-storepass", "changeit", "-keypass", "changeit")
                .redirectErrorStream(true).start();
        p.getInputStream().readAllBytes();
        assertEquals(0, p.waitFor());
        KeyStore k = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(ks)) {
            k.load(in, "changeit".toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(k, "changeit".toCharArray());
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(k);
        ssl = SSLContext.getInstance("TLS");
        ssl.init(kmf.getKeyManagers(), tmf.getTrustManagers(), null);
        server = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(ssl));
        server.createContext("/", x -> {
            String body = published.get();
            int st = status.get();
            if (st == 302) x.getResponseHeaders().add("Location", "https://localhost:1/elsewhere");
            byte[] b = body == null || st != 200 ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(body == null && st == 200 ? 404 : st, b.length == 0 ? -1 : b.length);
            if (b.length > 0) x.getResponseBody().write(b);
            x.close();
        });
        server.start();
        url = "https://localhost:" + server.getAddress().getPort();
    }

    @AfterAll
    static void stop() {
        server.stop(0);
    }

    @BeforeEach
    void reset() {
        published.set(null);
        status.set(200);
    }

    RemoteHostCheck check() {
        return new RemoteHostCheck(store, HttpClient.newBuilder().sslContext(ssl).followRedirects(HttpClient.Redirect.NEVER).build());
    }

    static String refusal(org.junit.jupiter.api.function.Executable e) {
        return assertThrows(AngioException.class, e).getMessage();
    }

    @Test
    void httpOrPathsAreNeverAccepted() {
        assertTrue(refusal(() -> RemoteHostCheck.parse("http://staging.example.com")).contains("https://"));
        assertTrue(refusal(() -> RemoteHostCheck.parse("https://u:p@staging.example.com")).contains("user info"));
        assertTrue(refusal(() -> RemoteHostCheck.parse("https://staging.example.com/app")).contains("no path"));
    }

    @Test
    void refusedWithoutAToken() {
        assertTrue(refusal(() -> check().verify(url, true)).contains("devbuddy verify-host"));
    }

    @Test
    void refusedWithoutTheFlagEvenWithTheFile() throws Exception {
        published.set(check().token(url) + "\n");
        String why = refusal(() -> check().verify(url, false));
        assertTrue(why.contains("--i-own-this-host"), why);
    }

    @Test
    void refusedWithoutTheVerifyFile() throws Exception {
        check().token(url);
        assertTrue(refusal(() -> check().verify(url, true)).contains("could not be read"));
    }

    @Test
    void refusedWithAnotherToken() throws Exception {
        check().token(url);
        published.set("devbuddy-verify-00000000000000000000000000000000");
        assertTrue(refusal(() -> check().verify(url, true)).contains("does not match"));
    }

    @Test
    void aRedirectIsNotFollowed() throws Exception {
        published.set(check().token(url));
        status.set(302);
        assertTrue(refusal(() -> check().verify(url, true)).contains("without a redirect"));
    }

    @Test
    void acceptedWithTheFileAndTheFlag() throws Exception {
        String t = check().token(url);
        assertEquals(t, check().token(url), "the same token until used");
        published.set(t + "\n");
        VerifiedTarget v = VerifiedTarget.remote(check(), url + "/", true);
        assertEquals(VerifiedTarget.Kind.REMOTE, v.kind());
        assertEquals(url + "/owners?x=1", v.resolve("/owners?x=1").toString());
        assertThrows(AngioException.class, () -> v.resolve("//evil.example.com/x"));
        assertThrows(AngioException.class, () -> v.resolve("@evil.example.com"));
    }

    @Test
    void loopbackTargetsStayLoopback() throws Exception {
        assertEquals(VerifiedTarget.Kind.LOOPBACK, VerifiedTarget.loopback("http://127.0.0.1:8080/").kind());
        assertThrows(AngioException.class, () -> VerifiedTarget.loopback("http://staging.example.com:8080"));
    }
}
