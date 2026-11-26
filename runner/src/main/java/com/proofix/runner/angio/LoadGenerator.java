package com.proofix.runner.angio;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Virtual users: each user is one Java 21 virtual thread sending the same request in a closed
 * loop (next request when the previous one is answered) until the end time. With a ramp-up the
 * users start evenly spread over it. Every request's latency and status is recorded.
 *
 * <p>[SEC] The target always goes through {@link LoopbackGuard}; redirects are never followed and
 * no proxy is used. Hard caps: {@link #MAX_USERS}, {@link #MAX_DURATION}, ramp-up no longer than
 * the duration, and {@link #MAX_REQUESTS} recorded requests (the run then stops early and says so).
 *
 * <p><b>Rate limits:</b> an HTTP 429, or a 503 with a {@code Retry-After} header, is the app's rate
 * limiter answering (all virtual users come from one machine). Those responses are counted as
 * {@code rateLimited}: not errors, not successes, and not in the latency numbers. The generator
 * never tries to get around a limiter: it sends no extra headers (only {@code Content-Type} with a
 * body), no varied source, and no retries; each user keeps its closed loop unchanged.
 */
public final class LoadGenerator {

    public static final int MAX_USERS = 200;
    public static final Duration MAX_DURATION = Duration.ofMinutes(5);
    public static final long MAX_REQUESTS = 1_000_000;
    public static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
    static final int MAX_BODY_BYTES = 64 * 1024;
    static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE");

    /** What to send. {@code path} starts with "/"; {@code body} may be null (no body). */
    public record Spec(String baseUrl, String method, String path, byte[] body, int users, Duration duration,
                       Duration rampUp) {}

    /**
     * One run's outcome. {@code requests} counts every answer (successes + errors + rateLimited).
     * {@code errorsByKind}: HTTP status ("500"), "timeout" or "io-error". {@code rateLimitedByKind}:
     * "429" or "503" (503 only with Retry-After). {@code latency} covers the requests that were not
     * rate-limited.
     */
    public record Result(long startedAtEpochMillis, long elapsedNanos, long requests, long successes, long errors,
                         Map<String, Long> errorsByKind, LatencyStats latency, double requestsPerSecond,
                         boolean stoppedAtRequestCap, long rateLimited, Map<String, Long> rateLimitedByKind) {

        /** Without rate-limited responses. */
        public Result(long startedAtEpochMillis, long elapsedNanos, long requests, long successes, long errors,
                      Map<String, Long> errorsByKind, LatencyStats latency, double requestsPerSecond,
                      boolean stoppedAtRequestCap) {
            this(startedAtEpochMillis, elapsedNanos, requests, successes, errors, errorsByKind, latency, requestsPerSecond,
                    stoppedAtRequestCap, 0, Map.of());
        }

        /** The requests the app itself answered (not its rate limiter). */
        public long answered() {
            return requests - rateLimited;
        }
    }

    private final long maxRequests;

    public LoadGenerator() {
        this(MAX_REQUESTS);
    }

    /** Tests lower the request cap. */
    LoadGenerator(long maxRequests) {
        this.maxRequests = maxRequests;
    }

    /** Checks the spec against the caps and the loopback rule; returns the full target URI. */
    public static URI validate(Spec s) throws AngioException {
        if (s.users() < 1 || s.users() > MAX_USERS) {
            throw new AngioException("users must be between 1 and " + MAX_USERS + " (got " + s.users() + ")");
        }
        if (s.duration() == null || s.duration().isNegative() || s.duration().isZero()
                || s.duration().compareTo(MAX_DURATION) > 0) {
            throw new AngioException("duration must be more than 0 and at most " + MAX_DURATION.toMinutes() + " minutes");
        }
        Duration ramp = s.rampUp() == null ? Duration.ZERO : s.rampUp();
        if (ramp.isNegative() || ramp.compareTo(s.duration()) > 0) {
            throw new AngioException("ramp-up must be between 0 and the duration");
        }
        if (s.method() == null || !METHODS.contains(s.method().toUpperCase(Locale.ROOT))) {
            throw new AngioException("method must be one of " + String.join(", ", new java.util.TreeSet<>(METHODS)));
        }
        if (s.body() != null && s.body().length > MAX_BODY_BYTES) {
            throw new AngioException("request body is larger than " + MAX_BODY_BYTES / 1024 + " KB");
        }
        if (s.path() == null || !s.path().startsWith("/") || s.path().startsWith("//")) {
            throw new AngioException("endpoint path must start with a single /");
        }
        URI base = LoopbackGuard.check(s.baseUrl());
        if (base.getRawQuery() != null || base.getRawFragment() != null
                || (base.getRawPath() != null && !base.getRawPath().isEmpty() && !base.getRawPath().equals("/"))) {
            throw new AngioException("the base URL must be scheme://host:port only (no path or query)");
        }
        URI target;
        try {
            target = new URI(base.getScheme(), null, base.getHost(), base.getPort(), s.path(), null, null);
        } catch (java.net.URISyntaxException e) {
            throw new AngioException("endpoint path is not a valid URL path");
        }
        // the combined URI must still be the same loopback host
        LoopbackGuard.check(target.toString());
        return target;
    }

    public Result run(Spec s) throws AngioException {
        URI target = validate(s);
        String method = s.method().toUpperCase(Locale.ROOT);
        Duration ramp = s.rampUp() == null ? Duration.ZERO : s.rampUp();
        HttpRequest.BodyPublisher publisher = s.body() == null
                ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(s.body());
        HttpRequest.Builder rb = HttpRequest.newBuilder(target).timeout(REQUEST_TIMEOUT).method(method, publisher);
        if (s.body() != null) rb.header("Content-Type", "application/json");
        HttpRequest request = rb.build();

        AtomicLong recorded = new AtomicLong();
        User[] users = new User[s.users()];
        long startedAt = System.currentTimeMillis();
        long t0 = System.nanoTime();
        long deadline = t0 + s.duration().toNanos();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
             HttpClient client = HttpClient.newBuilder()
                     .followRedirects(HttpClient.Redirect.NEVER)
                     .proxy(HttpClient.Builder.NO_PROXY)
                     .connectTimeout(Duration.ofSeconds(5))
                     .executor(pool)
                     .build()) {
            ExecutorService userThreads = Executors.newVirtualThreadPerTaskExecutor();
            for (int i = 0; i < users.length; i++) {
                User u = new User();
                users[i] = u;
                long startAt = t0 + (users.length == 1 ? 0 : ramp.toNanos() * i / users.length);
                userThreads.submit(() -> u.loop(client, request, startAt, deadline, recorded, maxRequests));
            }
            userThreads.close(); // waits for every user to finish its last request
        }
        long elapsed = System.nanoTime() - t0;

        long total = 0;
        for (User u : users) total += u.n;
        long[] latencies = new long[(int) total];
        long successes = 0;
        long limited = 0;
        Map<String, Long> errors = new TreeMap<>();
        Map<String, Long> limitedByKind = new TreeMap<>();
        int k = 0;
        for (User u : users) {
            for (int j = 0; j < u.n; j++) {
                int st = u.status[j];
                if (st == 429 || st == RATE_LIMITED_503) {
                    limited++;
                    limitedByKind.merge(st == 429 ? "429" : "503", 1L, Long::sum);
                    continue; // the limiter's answer: not timed
                }
                latencies[k++] = u.latency[j];
                if (st >= 200 && st < 300) successes++;
                else errors.merge(kind(st), 1L, Long::sum);
            }
        }
        double seconds = elapsed / 1e9;
        return new Result(startedAt, elapsed, total, successes, total - successes - limited, errors,
                LatencyStats.of(Arrays.copyOf(latencies, k)), seconds > 0 ? total / seconds : 0,
                recorded.get() >= maxRequests, limited, limitedByKind);
    }

    static final int TIMEOUT = -1;
    static final int IO_ERROR = -2;
    /** A 503 that carried Retry-After (a plain 503 stays an error). */
    static final int RATE_LIMITED_503 = -3;

    /** 429 as it is; 503 with Retry-After becomes {@link #RATE_LIMITED_503}; anything else as it is. */
    static int classify(int status, boolean retryAfter) {
        return status == 503 && retryAfter ? RATE_LIMITED_503 : status;
    }

    private static String kind(int status) {
        return status == TIMEOUT ? "timeout" : status == IO_ERROR ? "io-error" : Integer.toString(status);
    }

    /** One virtual user's recordings (only its own thread writes them). */
    private static final class User {
        long[] latency = new long[256];
        int[] status = new int[256];
        int n;

        void loop(HttpClient client, HttpRequest request, long startAt, long deadline, AtomicLong recorded, long max) {
            try {
                long wait = startAt - System.nanoTime();
                if (wait > 0) Thread.sleep(Duration.ofNanos(wait));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            while (System.nanoTime() < deadline && !Thread.currentThread().isInterrupted()) {
                if (recorded.incrementAndGet() > max) {
                    recorded.set(max);
                    return;
                }
                long begin = System.nanoTime();
                int st;
                try {
                    HttpResponse<Void> r = client.send(request, HttpResponse.BodyHandlers.discarding());
                    st = classify(r.statusCode(), r.headers().firstValue("Retry-After").isPresent());
                } catch (HttpTimeoutException e) {
                    st = TIMEOUT;
                } catch (IOException e) {
                    st = IO_ERROR;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                add(System.nanoTime() - begin, st);
            }
        }

        private void add(long nanos, int st) {
            if (n == latency.length) {
                latency = Arrays.copyOf(latency, n * 2);
                status = Arrays.copyOf(status, n * 2);
            }
            latency[n] = nanos;
            status[n] = st;
            n++;
        }
    }
}
