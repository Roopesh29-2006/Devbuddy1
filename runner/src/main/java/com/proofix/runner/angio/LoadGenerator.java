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

    /** What to send. {@code path} starts with "/"; {@code body} may be null (no body); {@code visitor}: who is logged in, null: nobody. */
    public record Spec(String baseUrl, String method, String path, byte[] body, int users, Duration duration,
                       Duration rampUp, Visitor visitor) {
        public Spec(String baseUrl, String method, String path, byte[] body, int users, Duration duration, Duration rampUp) {
            this(baseUrl, method, path, body, users, duration, rampUp, null);
        }
    }

    /** Judges the answers to a logged-in visitor; the first that asks for the login stops all users. */
    private static final class Login {
        final Visitor visitor;
        final ExecutorService users;
        volatile boolean lost;

        Login(Visitor visitor, ExecutorService users) {
            this.visitor = visitor;
            this.users = users;
        }

        /** True when the run is over. */
        boolean over(Visitor.Answer a) {
            if (!lost && visitor.asked(a.status(), a.headers(), a.body())) {
                lost = true;
                users.shutdownNow();
            }
            return lost;
        }
    }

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

    /**
     * A level's numbers so far, while it runs: {@code requests} answered so far (including rate-limited),
     * {@code errors}, {@code rateLimited}, the average and the p50, p95 and p99 of the timed answers so far. These
     * three come from a histogram with 5%-wide buckets (within about 5%); the level's final numbers are exact
     * and computed as before, from every request's own recording.
     */
    public record Snapshot(int users, long elapsedMillis, long requests, long errors, long rateLimited, double avgMs,
                           double p50Ms, double p95Ms, double p99Ms) {}

    /** Gets a {@link Snapshot} about once a second while a run lasts (on its own thread; it must return quickly). */
    public interface Progress {
        void second(Snapshot s);
    }

    /** How often the progress callback gets a snapshot. */
    static final Duration PROGRESS_EVERY = Duration.ofSeconds(1);

    /** Counters shared by every virtual user while a progress callback listens: a few atomic adds per request. */
    static final class Live {
        /** Bucket {@code b} holds latencies up to {@code BASE^(b+1)} microseconds. */
        static final double BASE = 1.05;
        static final int BUCKETS = 420;
        final java.util.concurrent.atomic.LongAdder requests = new java.util.concurrent.atomic.LongAdder();
        final java.util.concurrent.atomic.LongAdder errors = new java.util.concurrent.atomic.LongAdder();
        final java.util.concurrent.atomic.LongAdder limited = new java.util.concurrent.atomic.LongAdder();
        final java.util.concurrent.atomic.LongAdder timed = new java.util.concurrent.atomic.LongAdder();
        final java.util.concurrent.atomic.LongAdder sumNanos = new java.util.concurrent.atomic.LongAdder();
        final java.util.concurrent.atomic.AtomicLongArray histogram = new java.util.concurrent.atomic.AtomicLongArray(BUCKETS);

        static int bucket(long nanos) {
            double us = Math.max(1, nanos / 1000.0);
            int b = (int) Math.floor(Math.log(us) / Math.log(BASE));
            return Math.max(0, Math.min(BUCKETS - 1, b));
        }

        /** The same classification as the final result: rate-limited answers are counted but not timed. */
        void record(long nanos, int status) {
            requests.increment();
            if (status == 429 || status == RATE_LIMITED_503) {
                limited.increment();
                return;
            }
            if (status < 200 || status >= 300) errors.increment();
            timed.increment();
            sumNanos.add(nanos);
            histogram.incrementAndGet(bucket(nanos));
        }

        /** The upper bound of the bucket where this percentile of the timed answers falls, in ms (0 when none). */
        double percentileMs(double share) {
            long n = 0;
            long[] counts = new long[BUCKETS];
            for (int i = 0; i < BUCKETS; i++) {
                counts[i] = histogram.get(i);
                n += counts[i];
            }
            if (n == 0) return 0;
            long rank = (long) Math.ceil(share * n);
            long seen = 0;
            for (int i = 0; i < BUCKETS; i++) {
                seen += counts[i];
                if (seen >= rank) return Math.pow(BASE, i + 1) / 1000.0;
            }
            return Math.pow(BASE, BUCKETS) / 1000.0;
        }

        Snapshot snapshot(int users, long elapsedNanos) {
            long t = timed.sum();
            return new Snapshot(users, elapsedNanos / 1_000_000, requests.sum(), errors.sum(), limited.sum(),
                    t == 0 ? 0 : sumNanos.sum() / 1e6 / t, percentileMs(0.50), percentileMs(0.95), percentileMs(0.99));
        }
    }

    /** How long after the last request's own time limit the users may take to end before they are stopped. */
    static final Duration USERS_GRACE = Duration.ofSeconds(5);

    private final long maxRequests;
    private final Duration requestTimeout;
    private final Duration usersGrace;

    public LoadGenerator() {
        this(MAX_REQUESTS);
    }

    /** Tests lower the request cap. */
    LoadGenerator(long maxRequests) {
        this(maxRequests, REQUEST_TIMEOUT, USERS_GRACE);
    }

    /** Tests shorten the waits. */
    LoadGenerator(long maxRequests, Duration requestTimeout, Duration usersGrace) {
        this.maxRequests = maxRequests;
        this.requestTimeout = requestTimeout;
        this.usersGrace = usersGrace;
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
        try { // as it is: "?" begins the query and "%20" is encoded already
            target = new URI(base.getScheme() + "://" + base.getRawAuthority() + s.path());
        } catch (java.net.URISyntaxException asItIs) {
            try {
                target = new URI(base.getScheme(), null, base.getHost(), base.getPort(), s.path(), null, null);
            } catch (java.net.URISyntaxException e) {
                throw new AngioException("endpoint path is not a valid URL path");
            }
        }
        // the combined URI must still be the same loopback host
        LoopbackGuard.check(target.toString());
        return target;
    }

    public Result run(Spec s) throws AngioException {
        return run(s, null);
    }

    /**
     * {@link #run(Spec)}, telling {@code progress} (or nobody, when null) the numbers so far about once a second.
     * The result is the same either way.
     */
    public Result run(Spec s, Progress progress) throws AngioException {
        URI target = validate(s);
        Live live = progress == null ? null : new Live();
        String method = s.method().toUpperCase(Locale.ROOT);
        Duration ramp = s.rampUp() == null ? Duration.ZERO : s.rampUp();
        HttpRequest.BodyPublisher publisher = s.body() == null
                ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(s.body());
        HttpRequest.Builder rb = HttpRequest.newBuilder(target).timeout(requestTimeout).method(method, publisher);
        if (s.body() != null) rb.header("Content-Type", "application/json");
        if (s.visitor() != null) s.visitor().apply(rb, target);
        HttpRequest request = rb.build();

        AtomicLong recorded = new AtomicLong();
        User[] users = new User[s.users()];
        long startedAt = System.currentTimeMillis();
        long t0 = System.nanoTime();
        long deadline = t0 + s.duration().toNanos();
        java.util.concurrent.ScheduledExecutorService ticker = null;
        if (live != null) {
            ticker = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "load-progress");
                t.setDaemon(true);
                return t;
            });
            int n = s.users();
            ticker.scheduleAtFixedRate(() -> {
                try {
                    progress.second(live.snapshot(n, System.nanoTime() - t0));
                } catch (RuntimeException e) {
                    // a listener's failure never stops or changes the run
                }
            }, PROGRESS_EVERY.toMillis(), PROGRESS_EVERY.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
        }
        long elapsed;
        Login login = null;
        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .proxy(HttpClient.Builder.NO_PROXY)
                .connectTimeout(Duration.ofSeconds(5))
                .executor(pool)
                .build();
        try (BoundedClose closing = new BoundedClose(client, pool)) {
            ExecutorService userThreads = Executors.newVirtualThreadPerTaskExecutor();
            Login known = s.visitor() == null ? null : new Login(s.visitor(), userThreads);
            login = known;
            for (int i = 0; i < users.length; i++) {
                User u = new User(live);
                users[i] = u;
                long startAt = t0 + (users.length == 1 ? 0 : ramp.toNanos() * i / users.length);
                try {
                    userThreads.submit(() -> u.loop(client, request, startAt, deadline, recorded, maxRequests, known));
                } catch (java.util.concurrent.RejectedExecutionException e) {
                    if (known == null || !known.lost) throw e;
                    users[i] = null;
                    break; // the login was lost before the last user began
                }
            }
            finish(userThreads, deadline);
            elapsed = System.nanoTime() - t0; // before the connections are closed, which is not part of the test
        } finally {
            if (ticker != null) ticker.shutdownNow();
        }

        if (login != null && login.lost) throw new LoginLostException();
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

    /**
     * Waits for every user to finish its last request. The request's own time limit ends with the answer's headers, so an
     * answer that stalls halfway would hold its user forever: such users are stopped, and the request counts as a timeout.
     */
    private void finish(ExecutorService userThreads, long deadline) {
        userThreads.shutdown();
        long most = deadline - System.nanoTime() + requestTimeout.plus(usersGrace).toNanos();
        try {
            if (!userThreads.awaitTermination(most, java.util.concurrent.TimeUnit.NANOSECONDS)) userThreads.shutdownNow();
        } catch (InterruptedException e) {
            userThreads.shutdownNow();
            Thread.currentThread().interrupt();
        }
        userThreads.close(); // stopped users end at once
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
        /** The shared counters for the progress callback, or null (then nothing else is touched). */
        private final Live live;

        User(Live live) {
            this.live = live;
        }

        void loop(HttpClient client, HttpRequest request, long startAt, long deadline, AtomicLong recorded, long max, Login login) {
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
                    if (login != null) {
                        Visitor.Answer a = Visitor.send(client, request);
                        long took = System.nanoTime() - begin; // judging the answer is not part of the test
                        if (login.over(a)) return;
                        add(took, classify(a.status(), a.headers().firstValue("Retry-After").isPresent()));
                        continue;
                    }
                    HttpResponse<Void> r = client.send(request, HttpResponse.BodyHandlers.discarding());
                    st = classify(r.statusCode(), r.headers().firstValue("Retry-After").isPresent());
                } catch (HttpTimeoutException e) {
                    st = TIMEOUT;
                } catch (IOException e) {
                    st = IO_ERROR;
                } catch (InterruptedException e) {
                    add(System.nanoTime() - begin, TIMEOUT); // stopped while waiting for the rest of an answer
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
            if (live != null) live.record(nanos, st);
        }
    }
}
