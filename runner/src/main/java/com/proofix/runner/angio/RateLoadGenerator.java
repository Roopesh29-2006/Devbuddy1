package com.proofix.runner.angio;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Open-model load: requests are sent at a target rate (requests per second), each at its own intended send time,
 * whether or not earlier ones were answered (new users keep arriving when the app slows down). The pages are
 * used in turn (request i goes to page i mod n).
 *
 * <p><b>Latency is measured from the intended send time</b>, not from when the request actually left, so a
 * slow server or a late generator never makes the numbers look better (no coordinated omission).
 *
 * <p><b>The test machine as the limit:</b> the generator records its own scheduling lag (actual minus intended
 * send time), its process CPU share, the requests it could not send in time, and whether the in-flight cap was
 * hit. When any is too high the level is {@link Health#limited() limited by the test machine}, and must never be
 * read as the app's limit.
 *
 * <p><b>Stop rule:</b> when more than {@code stopErrorRate} of the requests answered in a second failed, for
 * {@code stopErrorSeconds} seconds in a row, the level stops at once and says so.
 *
 * <p>[SEC] Requests go only to a {@link VerifiedTarget}; no redirects, no proxy; the rate is capped
 * ({@link Caps#maxRate}); 429 and 503-with-Retry-After are counted as rate-limited, never retried around.
 */
public final class RateLoadGenerator {

    /** One page to send, resolved against a {@link VerifiedTarget} (the only way to make one). */
    public static final class Page {
        private final String name;
        private final String method;
        private final List<URI> uris;
        private final byte[] body;
        private final String contentType;

        private Page(String name, String method, List<URI> uris, byte[] body, String contentType) {
            this.name = name;
            this.method = method;
            this.uris = List.copyOf(uris);
            this.body = body;
            this.contentType = contentType;
        }

        /** {@code pathAndQuery} is resolved on the verified host; the method must be GET/POST/PUT/PATCH/DELETE. */
        public static Page of(VerifiedTarget target, String name, String method, String pathAndQuery, byte[] body,
                              String contentType) throws AngioException {
            return of(target, name, method, List.of(pathAndQuery), body, contentType);
        }

        /** One page sent to several addresses in turn (real ids read from the app), all on the verified host. */
        public static Page of(VerifiedTarget target, String name, String method, List<String> pathsAndQueries, byte[] body,
                              String contentType) throws AngioException {
            if (!java.util.Set.of("GET", "POST", "PUT", "PATCH", "DELETE").contains(method)) {
                throw new AngioException("method must be GET, POST, PUT, PATCH or DELETE");
            }
            if (body != null && body.length > 64 * 1024) throw new AngioException("a request body is larger than 64 KB");
            if (pathsAndQueries.isEmpty()) throw new AngioException("a page needs an address");
            List<URI> uris = new ArrayList<>();
            for (String p : pathsAndQueries) uris.add(target.resolve(p));
            return new Page(name, method, uris, body, contentType);
        }

        public String name() {
            return name;
        }

        public String method() {
            return method;
        }

        public URI uri() {
            return uris.get(0);
        }

        /** The address for this page's {@code k}-th request (addresses in turn). */
        public URI uri(long k) {
            return uris.get((int) (k % uris.size()));
        }

        public int addresses() {
            return uris.size();
        }

        byte[] body() {
            return body;
        }

        String contentType() {
            return contentType;
        }
    }

    public static final double SENT_SHARE = 0.95;
    public static final double COLLAPSE_SHARE = 0.5;
    public static final double COLLAPSE_ERRORS = 0.2;

    public record Caps(int maxRate, Duration maxLevel, double stopErrorRate, int stopErrorSeconds) {}

    /** {@code pages} non-empty; {@code rate} requests per second; {@code duration} at most the cap. */
    public record LevelSpec(double rate, Duration duration) {}

    /**
     * Whether the test machine kept up: {@code lagP99Ms} / {@code lagMaxMs} of the send start versus the intended
     * time, {@code generatorCpu} the share of all cores this process used (-1 when unknown), {@code systemCpu} the
     * whole machine's (-1 when unknown), {@code notSent} requests dropped at the in-flight cap.
     */
    public record Health(double lagP99Ms, double lagMaxMs, double generatorCpu, double systemCpu, long notSent,
                         boolean limited, String why) {}

    public record PageResult(String page, long sent, long ok, long errors, LatencyStats latency) {}

    /**
     * One level. {@code offeredRate}: the target rate; {@code sentRate}: requests sent per second;
     * {@code throughput}: answers per second (any status) over the level; {@code okThroughput}: 2xx/3xx answers per
     * second (both within the sending window); latencies in nanoseconds from the intended send time; {@code errors}: "timeout", "4xx", "5xx",
     * "connection" (and per status in {@code byStatus}).
     */
    public record LevelResult(double offeredRate, long scheduled, long sent, long answered, long ok, long redirects,
                              long rateLimited, Map<String, Long> errors, Map<String, Long> byStatus, double sentRate,
                              double throughput, double okThroughput, long meanNanos, long p50Nanos, long p95Nanos,
                              long p99Nanos, long maxNanos, List<PageResult> pages, Health health, String stopReason,
                              long elapsedNanos, long reloggedIn) {
        public long errorCount() {
            return errors.values().stream().mapToLong(Long::longValue).sum();
        }

        /** Errors among the answers the app gave (rate-limited ones left out). */
        /** Errors (timeouts and failed connections included) as a share of the requests sent, 429s left out. */
        public double errorShare() {
            long n = sent - rateLimited;
            return n <= 0 ? 0 : Math.min(1, (double) errorCount() / n);
        }

        /**
         * The app clearly fell over: the requests were sent (at least {@value #SENT_SHARE} of the rate) but fewer than
         * {@value #COLLAPSE_SHARE} of them were answered in time, or more than {@value #COLLAPSE_ERRORS} failed. A late
         * test machine changes latencies a little; it does not explain this, so such a level counts even when limited.
         */
        public boolean collapsed() {
            return sentRate >= SENT_SHARE * offeredRate && (throughput < COLLAPSE_SHARE * sentRate || errorShare() > COLLAPSE_ERRORS);
        }

        /** Failures on the app's side: 5xx answers, and requests that were sent but not answered in time. */
        public long serverSideErrors() {
            return errors.getOrDefault("5xx", 0L) + errors.getOrDefault("timeout", 0L);
        }

        /** Failures on this machine's side: connections refused, reset or not made (socket or port exhaustion here). */
        public long machineSideErrors() {
            return errors.getOrDefault("connection", 0L);
        }
    }

    /** About once a second while a level runs. */
    public interface Progress {
        void second(double rate, long elapsedMillis, long answered, long errors, double p95Ms);
    }

    public static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
    /** After the last send, how long answers still in flight are awaited; later ones count as timeouts. */
    public static final Duration DRAIN = Duration.ofSeconds(15);
    /** At most this many requests in flight; beyond, the test machine is the limit (requests are not sent). */
    public static final int MAX_IN_FLIGHT = 20_000;
    public static final int HARD_MAX_RATE = 20_000;
    /** Limits above which a level is "limited by the test machine". */
    public static final double LAG_P99_LIMIT_MS = 20;
    public static final double GENERATOR_CPU_LIMIT = 0.80;
    public static final double NOT_SENT_LIMIT = 0.01;

    static final int TIMEOUT = -1;
    static final int CONNECTION = -2;
    static final int NOT_SENT = -4;
    static final int RATE_LIMITED_503 = -3;

    private final RequestAuth auth;
    private final Duration requestTimeout;
    private final Duration drain;
    private final Visitor visitor;

    public RateLoadGenerator(RequestAuth auth) {
        this(auth, REQUEST_TIMEOUT, DRAIN);
    }

    /** Tests shorten the timeouts. */
    public RateLoadGenerator(RequestAuth auth, Duration requestTimeout, Duration drain) {
        this(auth, requestTimeout, drain, null);
    }

    private RateLoadGenerator(RequestAuth auth, Duration requestTimeout, Duration drain, Visitor visitor) {
        this.auth = auth == null ? RequestAuth.none() : auth;
        this.requestTimeout = requestTimeout;
        this.drain = drain;
        this.visitor = visitor;
    }

    /** All requests come from this logged-in visitor; null: from nobody. A lost login ends {@link #run} with a {@link LoginLostException}. */
    public static RateLoadGenerator as(Visitor visitor) {
        return new RateLoadGenerator(null, REQUEST_TIMEOUT, DRAIN, visitor);
    }

    public static void check(List<Page> pages, LevelSpec spec, Caps caps) throws AngioException {
        if (pages.isEmpty()) throw new AngioException("no page to send to");
        if (caps.maxRate() < 1 || caps.maxRate() > HARD_MAX_RATE) throw new AngioException("the rate cap must be 1 to " + HARD_MAX_RATE);
        if (!(spec.rate() > 0) || spec.rate() > caps.maxRate()) {
            throw new AngioException("the rate must be above 0 and at most the cap of " + caps.maxRate() + " per second");
        }
        if (spec.duration().isZero() || spec.duration().isNegative() || spec.duration().compareTo(caps.maxLevel()) > 0) {
            throw new AngioException("a level must last more than 0 and at most " + caps.maxLevel().toSeconds() + " seconds");
        }
    }

    public LevelResult run(List<Page> pages, LevelSpec spec, Caps caps, Progress progress) throws AngioException {
        check(pages, spec, caps);
        long intervalNanos = Math.max(1, Math.round(1e9 / spec.rate()));
        int scheduled = (int) Math.min(Integer.MAX_VALUE - 8, Math.max(1, spec.duration().toNanos() / intervalNanos));
        AtomicLongArray latency = new AtomicLongArray(scheduled);
        int[] status = new int[scheduled];
        long[] lag = new long[scheduled];
        AtomicInteger inFlight = new AtomicInteger();
        AtomicBoolean stop = new AtomicBoolean();
        AtomicBoolean lost = new AtomicBoolean();
        Second[] seconds = new Second[(int) (spec.duration().toSeconds() + drain.toSeconds() + requestTimeout.toSeconds() + 5)];
        for (int i = 0; i < seconds.length; i++) seconds[i] = new Second();
        java.util.concurrent.atomic.AtomicReference<String> stopReason = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicLong relogged = new java.util.concurrent.atomic.AtomicLong();

        warmUp(); // all of this before the start time: it takes up to half a second in a fresh program
        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        HttpClient client = client(pool);

        com.sun.management.OperatingSystemMXBean os = osBean();
        long cpu0 = os == null ? -1 : os.getProcessCpuTime();
        double[] systemCpu = {0, 0};

        long t0 = System.nanoTime() + Duration.ofMillis(50).toNanos(); // let the scheduler get ready
        java.util.concurrent.ScheduledExecutorService ticker = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "rate-load-ticker");
            t.setDaemon(true);
            return t;
        });
        ticker.scheduleAtFixedRate(() -> {
            try {
                int sec = (int) ((System.nanoTime() - t0) / 1_000_000_000L) - 1;
                if (sec >= 0 && sec < seconds.length) {
                    if (stopRule(seconds, sec, caps) && stopReason.compareAndSet(null, "more than "
                            + Math.round(caps.stopErrorRate() * 100) + "% of requests failed for " + caps.stopErrorSeconds()
                            + " seconds in a row")) {
                        stop.set(true); // after the reason, so whoever sees the stop also sees why
                    }
                }
                if (os != null) {
                    double s = os.getCpuLoad();
                    if (s >= 0) {
                        systemCpu[0] += s;
                        systemCpu[1]++;
                    }
                }
                if (progress != null) {
                    long answered = 0;
                    long errs = 0;
                    for (Second x : seconds) {
                        answered += x.answered.get();
                        errs += x.errors.get();
                    }
                    progress.second(spec.rate(), (System.nanoTime() - t0) / 1_000_000, answered, errs, recentP95(latency, status));
                }
            } catch (RuntimeException e) {
                // a listener's failure never stops or changes the run
            }
        }, 1000, 1000, TimeUnit.MILLISECONDS);

        int sentUpTo = 0;
        try (BoundedClose closing = new BoundedClose(client, pool)) {
            ExecutorService senders = Executors.newVirtualThreadPerTaskExecutor();
            for (int i = 0; i < scheduled && !stop.get(); i++) {
                long intended = t0 + i * intervalNanos;
                long wait = intended - System.nanoTime();
                if (wait > 2 * WAKE_MARGIN_NANOS) sleep(wait - WAKE_MARGIN_NANOS);
                while (System.nanoTime() < intended) Thread.onSpinWait();
                sentUpTo = i + 1;
                if (inFlight.get() >= MAX_IN_FLIGHT) {
                    status[i] = NOT_SENT;
                    continue;
                }
                inFlight.incrementAndGet();
                final int idx = i;
                Page page = pages.get(i % pages.size());
                URI to = page.uri(i / pages.size());
                senders.submit(() -> {
                    long start = System.nanoTime();
                    lag[idx] = start - intended;
                    Visitor.Answer[] answer = visitor == null ? null : new Visitor.Answer[1];
                    int st = send(client, page, to, answer);
                    if (st == 401 && auth.onUnauthorized()) relogged.incrementAndGet();
                    long done = System.nanoTime();
                    status[idx] = st;
                    latency.set(idx, done - intended);
                    int sec = (int) Math.max(0, (done - t0) / 1_000_000_000L);
                    if (sec < seconds.length) seconds[sec].add(st);
                    inFlight.decrementAndGet();
                    if (answer != null && answer[0] != null && !lost.get() && visitor.asked(answer[0].status(), answer[0].headers(), answer[0].body())) {
                        lost.set(true);
                        stop.set(true);
                    }
                });
            }
            long sendEnd = System.nanoTime();
            senders.shutdown();
            if (lost.get()) senders.shutdownNow();
            boolean drained;
            try {
                drained = senders.awaitTermination(drain.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                drained = false;
            }
            if (!drained) senders.shutdownNow();
            if (lost.get()) throw new LoginLostException();
            long elapsed = Math.max(1, System.nanoTime() - t0);
            ticker.shutdownNow();
            long cpu1 = os == null ? -1 : os.getProcessCpuTime();
            int cores = Runtime.getRuntime().availableProcessors();
            double genCpu = cpu0 < 0 || cpu1 < 0 ? -1 : (cpu1 - cpu0) / (double) elapsed / cores;
            double sysCpu = systemCpu[1] == 0 ? -1 : systemCpu[0] / systemCpu[1];
            return result(pages, spec, intervalNanos, scheduled, sentUpTo, latency, status, lag, Math.max(1, sendEnd - t0), elapsed,
                    genCpu, sysCpu, stopReason.get(), relogged.get(), drain);
        } finally {
            ticker.shutdownNow();
        }
    }

    private static HttpClient client(ExecutorService pool) {
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER).proxy(HttpClient.Builder.NO_PROXY)
                .connectTimeout(Duration.ofSeconds(5)).executor(pool).build();
    }

    private static final AtomicBoolean WARM = new AtomicBoolean();
    private static final int WARM_REQUESTS = 20;

    /**
     * The first client and the first requests of a Java program are slow (250 and 110 ms measured), which made the first level
     * look limited by the test machine on every computer. Once per program they go to a little server of DevBuddy's own on
     * this machine; the app under test never sees them. A failure only means a cold start, as before.
     */
    private static void warmUp() {
        if (!WARM.compareAndSet(false, true)) return;
        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        HttpClient client = client(pool);
        try (java.net.ServerSocket server = new java.net.ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress());
             BoundedClose closing = new BoundedClose(client, pool)) {
            server.setSoTimeout(1000);
            Thread answers = Thread.ofVirtual().start(() -> {
                for (int i = 0; i < WARM_REQUESTS; i++) {
                    try (java.net.Socket s = server.accept()) {
                        s.setSoTimeout(1000);
                        java.io.BufferedReader in = new java.io.BufferedReader(new java.io.InputStreamReader(s.getInputStream(), java.nio.charset.StandardCharsets.US_ASCII));
                        for (String line = in.readLine(); line != null && !line.isEmpty(); line = in.readLine()) { }
                        s.getOutputStream().write("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                    } catch (IOException e) {
                        return;
                    }
                }
            });
            HttpRequest r = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getLocalPort() + "/")).timeout(Duration.ofSeconds(1)).build();
            for (int i = 0; i < WARM_REQUESTS; i++) client.send(r, HttpResponse.BodyHandlers.discarding());
            answers.join(1000);
        } catch (IOException | RuntimeException e) {
            // a cold start then
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * How early to wake up before a send; the rest is spun. Windows wakes a sleeping thread up to about a
     * millisecond late even with the timer {@link Thread#sleep(Duration)} uses there. {@code parkNanos} uses the
     * coarse 15.6 ms timer, which alone made requests leave 15 to 28 ms late and marked every level as limited.
     */
    private static final long WAKE_MARGIN_NANOS =
            System.getProperty("os.name", "").startsWith("Windows") ? 2_000_000 : 100_000;

    private static void sleep(long nanos) {
        try {
            Thread.sleep(Duration.ofNanos(nanos));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); // the caller spins until the send time, then goes on
        }
    }

    /** {@code answer}: null, or where to put the answer to a logged-in visitor. */
    private int send(HttpClient client, Page p, URI to, Visitor.Answer[] answer) {
        HttpRequest.Builder b = HttpRequest.newBuilder(to).timeout(requestTimeout)
                .method(p.method(), p.body() == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(p.body()));
        if (p.body() != null) b.header("Content-Type", p.contentType() == null ? "application/json" : p.contentType());
        auth.apply(b);
        if (visitor != null) visitor.apply(b, to);
        try {
            if (answer != null) {
                answer[0] = Visitor.send(client, b.build());
                int st = answer[0].status();
                return st == 503 && answer[0].headers().firstValue("Retry-After").isPresent() ? RATE_LIMITED_503 : st;
            }
            HttpResponse<Void> r = client.send(b.build(), HttpResponse.BodyHandlers.discarding());
            int st = r.statusCode();
            return st == 503 && r.headers().firstValue("Retry-After").isPresent() ? RATE_LIMITED_503 : st;
        } catch (java.net.http.HttpConnectTimeoutException e) {
            return CONNECTION; // never connected: nothing was sent, so not the app's timeout
        } catch (HttpTimeoutException e) {
            return TIMEOUT;
        } catch (IOException e) {
            return CONNECTION;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return TIMEOUT;
        }
    }

    static boolean isError(int st) {
        return st == TIMEOUT || st == CONNECTION || st >= 400 && st != 429;
    }

    static boolean isLimited(int st) {
        return st == 429 || st == RATE_LIMITED_503;
    }

    /** Per second of completion: answers and errors. */
    static final class Second {
        final java.util.concurrent.atomic.AtomicLong answered = new java.util.concurrent.atomic.AtomicLong();
        final java.util.concurrent.atomic.AtomicLong errors = new java.util.concurrent.atomic.AtomicLong();

        void add(int st) {
            if (isLimited(st)) return;
            answered.incrementAndGet();
            if (isError(st)) errors.incrementAndGet();
        }
    }

    /** True when each of the last {@code stopErrorSeconds} full seconds had more than the error share. */
    static boolean stopRule(Second[] s, int lastFull, Caps caps) {
        if (lastFull + 1 < caps.stopErrorSeconds()) return false;
        for (int i = lastFull; i > lastFull - caps.stopErrorSeconds(); i--) {
            long a = s[i].answered.get();
            if (a == 0 || (double) s[i].errors.get() / a <= caps.stopErrorRate()) return false;
        }
        return true;
    }

    private static double recentP95(AtomicLongArray latency, int[] status) {
        int n = latency.length();
        long[] got = new long[Math.min(n, 5000)];
        int k = 0;
        for (int i = n - 1; i >= 0 && k < got.length; i--) {
            long v = latency.get(i);
            if (v > 0) got[k++] = v;
        }
        if (k == 0) return 0;
        return LatencyStats.rank(sortedCopy(got, k), 95) / 1e6;
    }

    private static long[] sortedCopy(long[] a, int k) {
        long[] c = Arrays.copyOf(a, k);
        Arrays.sort(c);
        return c;
    }

    /**
     * {@code sendNanos}: from the first intended send to the last send; throughput counts the answers that came back
     * within that window (answers drained afterwards would flatter a saturated app).
     */
    static LevelResult result(List<Page> pages, LevelSpec spec, long intervalNanos, int scheduled, int sentUpTo,
                              AtomicLongArray latency, int[] status, long[] lag, long sendNanos, long elapsed, double genCpu,
                              double sysCpu, String stopReason, long relogged, Duration drain) {
        long inWindow = 0;
        long okInWindow = 0;
        long sent = 0;
        long answered = 0;
        long ok = 0;
        long redirects = 0;
        long limited = 0;
        long notSent = 0;
        Map<String, Long> errors = new LinkedHashMap<>();
        for (String k : List.of("timeout", "4xx", "5xx", "connection")) errors.put(k, 0L);
        Map<String, Long> byStatus = new TreeMap<>();
        long[] timed = new long[sentUpTo];
        int nt = 0;
        long[] lags = new long[sentUpTo];
        int nl = 0;
        int np = pages.size();
        long[] pSent = new long[np];
        long[] pOk = new long[np];
        long[] pErr = new long[np];
        List<List<Long>> pLat = new ArrayList<>();
        for (int i = 0; i < np; i++) pLat.add(new ArrayList<>());
        for (int i = 0; i < sentUpTo; i++) {
            int st = status[i];
            if (st == NOT_SENT) {
                notSent++;
                continue;
            }
            sent++;
            lags[nl++] = lag[i];
            int pi = i % np;
            pSent[pi]++;
            long lat = latency.get(i);
            if (lat == 0) { // never answered within the drain: a timeout, as long as the level plus the drain
                st = TIMEOUT;
                lat = Math.max(1, sendNanos + drain.toNanos() - i * intervalNanos);
            }
            boolean within = i * intervalNanos + lat <= sendNanos;
            if (within && st != TIMEOUT && st != CONNECTION) {
                inWindow++;
                if (st >= 200 && st < 400) okInWindow++;
            }
            if (isLimited(st)) {
                limited++;
                answered++;
                byStatus.merge(st == 429 ? "429" : "503", 1L, Long::sum);
                continue;
            }
            timed[nt++] = lat;
            pLat.get(pi).add(lat);
            if (st == TIMEOUT) {
                errors.merge("timeout", 1L, Long::sum);
                pErr[pi]++;
                continue;
            }
            if (st == CONNECTION) {
                errors.merge("connection", 1L, Long::sum);
                pErr[pi]++;
                continue;
            }
            answered++;
            byStatus.merge(Integer.toString(st), 1L, Long::sum);
            if (st >= 500) {
                errors.merge("5xx", 1L, Long::sum);
                pErr[pi]++;
            } else if (st >= 400) {
                errors.merge("4xx", 1L, Long::sum);
                pErr[pi]++;
            } else {
                ok++;
                pOk[pi]++;
                if (st >= 300) redirects++;
            }
        }
        long[] t = Arrays.copyOf(timed, nt);
        Arrays.sort(t);
        long sum = 0;
        for (long v : t) sum += v;
        long[] l = Arrays.copyOf(lags, nl);
        Arrays.sort(l);
        double lagP99 = nl == 0 ? 0 : LatencyStats.rank(l, 99) / 1e6;
        double lagMax = nl == 0 ? 0 : l[nl - 1] / 1e6;
        double sendSecs = Math.max(1e-9, sendNanos / 1e9);
        List<PageResult> pr = new ArrayList<>();
        for (int i = 0; i < np; i++) {
            long[] pl = pLat.get(i).stream().mapToLong(Long::longValue).toArray();
            pr.add(new PageResult(pages.get(i).name(), pSent[i], pOk[i], pErr[i], LatencyStats.of(pl)));
        }
        List<String> why = new ArrayList<>();
        if (lagP99 > LAG_P99_LIMIT_MS) why.add("requests left up to " + Math.round(lagP99) + " ms late (p99)");
        if (genCpu > GENERATOR_CPU_LIMIT) why.add("the test tool used " + Math.round(genCpu * 100) + "% of the CPU");
        if (sentUpTo > 0 && notSent > NOT_SENT_LIMIT * sentUpTo) why.add(notSent + " requests could not be sent (too many in flight)");
        Health h = new Health(lagP99, lagMax, genCpu, sysCpu, notSent, !why.isEmpty(), String.join("; ", why));
        return new LevelResult(spec.rate(), scheduled, sent, answered, ok, redirects, limited, errors, byStatus,
                sent / sendSecs, inWindow / sendSecs, okInWindow / sendSecs, nt == 0 ? 0 : sum / nt, nt == 0 ? 0 : LatencyStats.rank(t, 50),
                nt == 0 ? 0 : LatencyStats.rank(t, 95), nt == 0 ? 0 : LatencyStats.rank(t, 99), nt == 0 ? 0 : t[nt - 1],
                pr, h, stopReason, elapsed, relogged);
    }

    private static com.sun.management.OperatingSystemMXBean osBean() {
        try {
            return ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean o ? o : null;
        } catch (RuntimeException | LinkageError e) {
            return null;
        }
    }
}
