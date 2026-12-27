package com.sofiauni.sqlanalyzer.demo.traffic;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Counts requests, errors and latencies per endpoint, and prints them at the end of a run.
 */
final class TrafficStats {

    private static final class EndpointStats {

        private final AtomicInteger errors = new AtomicInteger();
        private final ConcurrentLinkedQueue<Long> latenciesMs = new ConcurrentLinkedQueue<>();
    }

    private final Map<String, EndpointStats> statsByEndpoint = Collections.synchronizedMap(new TreeMap<>());
    private final AtomicInteger skipped = new AtomicInteger();
    /**
     * Why requests failed: an HTTP status or the client's exception, e.g. a connection reset under load.
     */
    private final Map<String, AtomicInteger> errorKinds = new ConcurrentHashMap<>();

    void recordResponse(String endpoint, long startedAt, int status) {

        record(endpoint, startedAt, status == 200 ? null : "HTTP " + status);
    }

    void recordFailure(String endpoint, long startedAt, Throwable error) {

        Throwable cause = error instanceof CompletionException && error.getCause() != null
                ? error.getCause()
                : error;
        record(endpoint, startedAt, cause.getClass().getSimpleName());
    }

    void recordSkipped() {

        skipped.incrementAndGet();
    }

    /**
     * @param errorKind why the request failed, or {@code null} if it succeeded
     */
    private void record(String endpoint, long startedAt, String errorKind) {

        EndpointStats stats = statsByEndpoint.computeIfAbsent(endpoint, key -> new EndpointStats());
        stats.latenciesMs.add(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt));

        if (errorKind != null) {
            stats.errors.incrementAndGet();
            errorKinds.computeIfAbsent(errorKind, key -> new AtomicInteger()).incrementAndGet();
        }
    }

    void printSummary(double elapsedS) {

        System.out.printf("%n%-36s %8s %8s %8s %8s%n", "endpoint", "requests", "errors", "p95 ms", "max ms");
        EndpointStats total = new EndpointStats();

        statsByEndpoint.forEach((endpoint, stats) -> {
            printRow(endpoint, stats);
            total.errors.addAndGet(stats.errors.get());
            total.latenciesMs.addAll(stats.latenciesMs);
        });

        printRow("total", total);
        System.out.printf("%.0f req/s on average over %.0f s%n", total.latenciesMs.size() / elapsedS, elapsedS);

        errorKinds.forEach((kind, count) ->
                System.out.printf("%d errors: %s%n", count.get(), kind));

        if (skipped.get() > 0) {
            System.out.printf("%d requests skipped: %d were already in flight%n",
                    skipped.get(), LoadGenerator.MAX_IN_FLIGHT);
        }
    }

    private static void printRow(String name, EndpointStats stats) {

        List<Long> sorted = stats.latenciesMs.stream().sorted().toList();

        // p95: 95% of the requests were at least this fast.
        long p95 = sorted.isEmpty()
                ? 0
                : sorted.get((int) Math.ceil(sorted.size() * 0.95) - 1);

        long max = sorted.isEmpty()
                ? 0 :
                sorted.getLast();

        System.out.printf("%-36s %8d %8d %8d %8d%n", name, sorted.size(), stats.errors.get(), p95, max);
    }
}
