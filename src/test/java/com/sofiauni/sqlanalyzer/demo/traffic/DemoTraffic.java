package com.sofiauni.sqlanalyzer.demo.traffic;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Sends a realistic traffic mix to a running demo app, so dashboards have something to show: mostly
 * healthy requests, some anti-patterns, and a rate that rises and falls. Run it with
 * {@code ./gradlew demoTraffic -Pseconds=300 -Prps=10}. Arguments: seconds, average requests per
 * second, base URL.
 */
public final class DemoTraffic {

    private static final int MAX_IN_FLIGHT = 50;
    private static final int SEEDED_ORDERS = 12;
    private static final double WAVE_PERIOD_S = 120;
    private static final double WAVE_AMPLITUDE = 0.6;
    private static final Duration IMPORT_INTERVAL = Duration.ofSeconds(10);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);

    private static final String HEALTHY = "GET /orders/{id}";
    private static final String IMPORT = "POST /import";

    /** Endpoint and its share of the traffic in percent; the healthy endpoint gets the rest. */
    private record Weighted(String endpoint, int percent) {
    }

    private static final List<Weighted> ANTI_PATTERNS = List.of(
            new Weighted("GET /orders", 12),
            new Weighted("GET /products", 8),
            new Weighted("GET /orders/{id}/repeated", 6),
            new Weighted("GET /products/raw", 4));

    private static final class Stats {
        private final AtomicInteger errors = new AtomicInteger();
        private final ConcurrentLinkedQueue<Long> latenciesMs = new ConcurrentLinkedQueue<>();
    }

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final Semaphore inFlight = new Semaphore(MAX_IN_FLIGHT);
    private final Map<String, Stats> statsByEndpoint = Collections.synchronizedMap(new TreeMap<>());
    private final String baseUrl;
    private int skipped;

    private DemoTraffic(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public static void main(String[] args) throws InterruptedException {
        int seconds = args.length > 0 ? Integer.parseInt(args[0]) : 300;
        double rps = args.length > 1 ? Double.parseDouble(args[1]) : 10;
        String baseUrl = args.length > 2 ? args[2] : "http://localhost:8080";
        if (seconds <= 0 || rps <= 0) {
            System.err.println("seconds and rps must be positive");
            System.exit(1);
        }

        DemoTraffic traffic = new DemoTraffic(baseUrl);
        String problem = traffic.checkDemoIsRunning();
        if (problem != null) {
            System.err.println("The demo app is not available at " + baseUrl + " (" + problem + "). "
                    + "Start it first, e.g. ./gradlew bootTestRun");
            System.exit(1);
        }

        System.out.printf("Sending about %.1f req/s to %s for %d s%n", rps, baseUrl, seconds);
        traffic.run(seconds, rps);
        traffic.printSummary();
    }

    /** @return what is wrong, or {@code null} if the demo answers */
    private String checkDemoIsRunning() throws InterruptedException {
        try {
            int status = client.send(request(HEALTHY), HttpResponse.BodyHandlers.discarding()).statusCode();
            return status == 200 ? null : "HTTP " + status;
        } catch (IOException e) {
            return e.getClass().getSimpleName();
        }
    }

    private void run(int seconds, double rps) throws InterruptedException {
        long start = System.nanoTime();
        long end = start + TimeUnit.SECONDS.toNanos(seconds);
        long nextRequest = start;
        long nextImport = start;

        while (nextRequest < end) {
            TimeUnit.NANOSECONDS.sleep(nextRequest - System.nanoTime());
            if (nextRequest >= nextImport) {
                send(IMPORT);
                nextImport += IMPORT_INTERVAL.toNanos();
            }
            send(pickEndpoint());

            double elapsedS = (nextRequest - start) / 1e9;
            double rate = rps * (1 + WAVE_AMPLITUDE * Math.sin(2 * Math.PI * elapsedS / WAVE_PERIOD_S));
            nextRequest += (long) (1e9 / rate);
        }
        // Every permit is back once the last response has arrived.
        inFlight.tryAcquire(MAX_IN_FLIGHT, REQUEST_TIMEOUT.toSeconds() + 1, TimeUnit.SECONDS);
    }

    private static String pickEndpoint() {
        int roll = ThreadLocalRandom.current().nextInt(100);
        for (Weighted candidate : ANTI_PATTERNS) {
            roll -= candidate.percent();
            if (roll < 0) {
                return candidate.endpoint();
            }
        }
        return HEALTHY;
    }

    private void send(String endpoint) {
        // Skip instead of queueing: a slow demo must not make this tool pile up requests.
        if (!inFlight.tryAcquire()) {
            skipped++;
            return;
        }
        Stats stats = statsByEndpoint.computeIfAbsent(endpoint, key -> new Stats());
        long startedAt = System.nanoTime();
        client.sendAsync(request(endpoint), HttpResponse.BodyHandlers.discarding())
                .whenComplete((response, error) -> {
                    stats.latenciesMs.add(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt));
                    if (error != null || response.statusCode() != 200) {
                        stats.errors.incrementAndGet();
                    }
                    inFlight.release();
                });
    }

    private HttpRequest request(String endpoint) {
        String[] methodAndPath = endpoint.split(" ");
        long orderId = ThreadLocalRandom.current().nextInt(SEEDED_ORDERS) + 1;
        String path = methodAndPath[1].replace("{id}", String.valueOf(orderId));
        String query = endpoint.equals(IMPORT) ? "?count=60" : "";
        return HttpRequest.newBuilder(URI.create(baseUrl + "/api/demo" + path + query))
                .method(methodAndPath[0], HttpRequest.BodyPublishers.noBody())
                .timeout(REQUEST_TIMEOUT)
                .build();
    }

    private void printSummary() {
        System.out.printf("%n%-28s %8s %8s %8s%n", "endpoint", "requests", "errors", "p95 ms");
        Stats total = new Stats();
        statsByEndpoint.forEach((endpoint, stats) -> {
            printRow(endpoint, stats);
            total.errors.addAndGet(stats.errors.get());
            total.latenciesMs.addAll(stats.latenciesMs);
        });
        printRow("total", total);
        if (skipped > 0) {
            System.out.printf("%d requests skipped: %d were already in flight%n", skipped, MAX_IN_FLIGHT);
        }
    }

    private static void printRow(String name, Stats stats) {
        List<Long> sorted = stats.latenciesMs.stream().sorted().toList();
        long p95 = sorted.isEmpty() ? 0 : sorted.get((int) Math.ceil(sorted.size() * 0.95) - 1);
        System.out.printf("%-28s %8d %8d %8d%n", name, sorted.size(), stats.errors.get(), p95);
    }
}
