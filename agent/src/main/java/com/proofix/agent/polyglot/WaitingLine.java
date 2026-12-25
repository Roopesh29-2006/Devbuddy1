package com.proofix.agent.polyglot;

import com.proofix.runner.angio.AngioException;
import com.proofix.runner.angio.LoadGenerator;
import com.proofix.runner.angio.LoopbackGuard;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * A page that gets slower with more users only because the server can't do more at once, as development servers do: an
 * address of the same app that doesn't exist then waits in the same line. Clears a breaking point only when nothing else
 * speaks against the page; in any doubt the warning stays.
 */
public final class WaitingLine {
    private WaitingLine() {}

    static final Duration EACH = Duration.ofSeconds(2);
    /** With more users a server answers more requests per second, up to its limit. The page may gain this much less than the unknown address. */
    static final double LESS_GAIN = 1.5;
    /** An unknown address that takes much longer than the page itself may have a problem of its own. */
    static final double NOT_SLOWER = 2;
    /** A page in a line of 5 takes 5 times as long; much longer than that has another reason. */
    static final double LONGER_THAN_THE_LINE = 1.5;
    private static final int LOOKS = 3;

    /**
     * The same result without its breaking point when the line explains it; else {@code r} itself. {@code lookedInside}: the
     * requests were traced; {@code problem}: a problem was found in them.
     */
    public static PolyglotRepoService.QuickCheckResult judge(PolyglotRepoService.QuickCheckResult r, int targetP95Ms, boolean lookedInside, boolean problem) {
        if (r.breakingPointUsers() == null || r.totalErrors() > 0 || !lookedInside || problem || !r.method().equals("GET")
                || r.peakP95Ms() > targetP95Ms || r.levels().size() < 2) return r;
        PolyglotRepoService.LevelSummary few = r.levels().get(0);
        PolyglotRepoService.LevelSummary many = r.levels().get(r.levels().size() - 1);
        if (few.rateLimited() + many.rateLimited() > 0 || many.users() <= few.users()) return r;
        if (many.avgMs() > few.avgMs() * many.users() / few.users() * LONGER_THAN_THE_LINE) return r;
        try {
            LoopbackGuard.check(r.baseUrl());
            String unknown = unknownAddress(r.baseUrl());
            if (unknown == null) return r;
            LoadGenerator.Result alone = load(r.baseUrl(), unknown, few.users());
            if (alone == null || alone.latency().avgNanos() / 1e6 > few.avgMs() * NOT_SLOWER) return r;
            LoadGenerator.Result together = load(r.baseUrl(), unknown, many.users());
            if (together == null || few.rps() <= 0) return r;
            if (together.requestsPerSecond() / alone.requestsPerSecond() > LESS_GAIN * many.rps() / few.rps()) return r;
        } catch (AngioException | RuntimeException e) {
            return r;
        }
        String why = "Slower with " + many.users() + " users, but not because of this page: the server can't do more at once, and even an address "
                + "of your app that doesn't exist waits in the same line. A production server with more workers waits less.";
        return new PolyglotRepoService.QuickCheckResult(r.baseUrl(), r.method(), r.path(), r.health(), r.levels(), null, null, r.earlyStopReason(),
                PolyglotRepoService.HEALTHY, r.summaryText().replaceFirst("Breaking point: about \\d+ users? \\([^\\n]*?\\)\\.", why), r.totalRequests(),
                r.totalErrors(), r.peakRps(), r.baselineP95Ms(), r.peakP95Ms());
    }

    /** Null when requests stayed without an answer or a rate limiter answered. */
    private static LoadGenerator.Result load(String baseUrl, String path, int users) throws AngioException {
        LoadGenerator.Result r = new LoadGenerator().run(new LoadGenerator.Spec(baseUrl, "GET", path, null, users, EACH, Duration.ZERO));
        long unanswered = r.errorsByKind().getOrDefault("timeout", 0L) + r.errorsByKind().getOrDefault("io-error", 0L);
        return r.requests() == 0 || unanswered > 0 || r.rateLimited() > 0 ? null : r;
    }

    /**
     * An address that the app answers with 404, some apps only after a redirect to the same one with a "/" at its end; null
     * when it doesn't. Asked for twice, so that what the app loads for its first such answer isn't measured.
     */
    private static String unknownAddress(String baseUrl) {
        String path = "/devbuddy-" + UUID.randomUUID();
        try (HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER)
                .proxy(HttpClient.Builder.NO_PROXY).build()) {
            for (String address : List.of(path, path + "/")) {
                HttpRequest q = HttpRequest.newBuilder(URI.create(baseUrl + address)).timeout(Duration.ofSeconds(5)).GET().build();
                http.send(q, HttpResponse.BodyHandlers.discarding());
                int status = http.send(q, HttpResponse.BodyHandlers.discarding()).statusCode();
                if (status == 404) return address;
                if (status != 301 && status != 302 && status != 308) return null;
            }
            return null;
        } catch (java.io.IOException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }
}
