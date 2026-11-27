package com.proofix.agent.app;

import com.proofix.agent.Thresholds;
import com.proofix.agent.model.RetryingLlm;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * When the app counts as up: any HTTP answer from base-url + ready path (any status), and, when a
 * ready-log text is given, a line of its output containing it. Polled every
 * {@link Thresholds#APP_READY_POLL} until the timeout; this is the only waiting DevBuddy does for the
 * app. Base URLs are loopback only (checked by the options).
 */
public final class ReadyCheck {
    private ReadyCheck() {}

    public enum Outcome { READY, EXITED, TIMED_OUT }

    /** One look: does the app answer HTTP at {@code url}? */
    public static boolean answers(String url) {
        HttpClient c = HttpClient.newBuilder().connectTimeout(Thresholds.APP_PROBE_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER).build();
        try {
            c.send(HttpRequest.newBuilder(URI.create(url)).timeout(Thresholds.APP_PROBE_TIMEOUT).GET().build(),
                    HttpResponse.BodyHandlers.discarding());
            return true;
        } catch (IOException | IllegalArgumentException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** True when something already listens on the base URL's port (then DevBuddy starts nothing). */
    public static boolean portBusy(String baseUrl) {
        URI u = URI.create(baseUrl);
        int port = u.getPort() > 0 ? u.getPort() : "https".equalsIgnoreCase(u.getScheme()) ? 443 : 80;
        String host = u.getHost() == null ? "127.0.0.1" : u.getHost().replace("[", "").replace("]", "");
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), (int) Thresholds.PORT_CHECK_TIMEOUT.toMillis());
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** Waits until the app is ready, has exited, or {@code timeout} passed. */
    public static Outcome await(AppProcess app, String url, String logText, Path log, Duration timeout, Clock clock,
                                RetryingLlm.Sleeper sleeper) {
        Instant end = clock.instant().plus(timeout);
        while (true) {
            if (!app.isAlive()) return Outcome.EXITED;
            if (answers(url) && (logText == null || logHas(log, logText))) return Outcome.READY;
            if (!clock.instant().isBefore(end)) return Outcome.TIMED_OUT;
            try {
                sleeper.sleep(Thresholds.APP_READY_POLL);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Outcome.TIMED_OUT;
            }
        }
    }

    static boolean logHas(Path log, String text) {
        try {
            return Files.isRegularFile(log) && new String(Files.readAllBytes(log), StandardCharsets.UTF_8).contains(text);
        } catch (IOException e) {
            return false;
        }
    }
}
