package com.proofix.runner.angio;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Closes a load generator's HTTP client and its threads in a limited time. {@link HttpClient#close()} waits without a
 * limit until every request has ended; after interrupted requests it was seen to wait forever (Java 21.0.5, Windows),
 * so a finished load test never returned. The measurements are complete before this runs; nothing here changes them.
 */
final class BoundedClose implements AutoCloseable {

    static final Duration LIMIT = Duration.ofSeconds(2);

    private final HttpClient client;
    private final ExecutorService pool;
    private final Duration limit;

    BoundedClose(HttpClient client, ExecutorService pool) {
        this(client, pool, LIMIT);
    }

    BoundedClose(HttpClient client, ExecutorService pool, Duration limit) {
        this.client = client;
        this.pool = pool;
        this.limit = limit;
    }

    @Override
    public void close() {
        boolean interrupted = false;
        client.shutdown();
        try {
            if (!client.awaitTermination(limit)) {
                client.shutdownNow();
                client.awaitTermination(limit);
            }
        } catch (InterruptedException e) {
            interrupted = true;
            client.shutdownNow();
        }
        pool.shutdown();
        try {
            if (interrupted || !pool.awaitTermination(limit.toMillis(), TimeUnit.MILLISECONDS)) pool.shutdownNow();
        } catch (InterruptedException e) {
            interrupted = true;
            pool.shutdownNow();
        }
        if (interrupted) Thread.currentThread().interrupt();
    }
}
