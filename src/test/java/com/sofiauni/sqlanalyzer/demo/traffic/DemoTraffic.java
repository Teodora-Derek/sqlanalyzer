package com.sofiauni.sqlanalyzer.demo.traffic;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Sends traffic to a running demo app, so dashboards have something to show and the analyzer can be
 * observed under load. Run it with {@code ./gradlew demoTraffic -Pscenario=mix}. Arguments are
 * {@code key=value} pairs:
 * <ul>
 *   <li>{@code scenario}: one of
 *     <ul>
 *       <li>{@code mix} (default): a realistic mix at a rate that rises and falls around {@code rps}</li>
 *       <li>{@code burst}: {@code concurrency} clients, each sending its next request as soon as the
 *           last one is answered: the most the demo can take</li>
 *       <li>{@code spike}: {@code burst} for 10 s, then 20 s idle, repeated</li>
 *       <li>{@code flood}: {@code concurrency} clients on requests that run {@code queries} queries each</li>
 *       <li>{@code slow}: {@code mix} plus 10% requests with a 600 ms query</li>
 *     </ul></li>
 *   <li>{@code seconds}: run time; defaults to 300 for mix and slow, 120 for spike, 60 otherwise</li>
 *   <li>{@code rps} (mix, slow; default 10), {@code concurrency} (burst, spike, flood; default 100),
 *       {@code queries} (flood; default 2000), {@code baseUrl} (default http://localhost:8080)</li>
 * </ul>
 * At the end it prints the requests sent per endpoint and what the analyzer did meanwhile.
 */
public final class DemoTraffic {

    private static final int MAX_IN_FLIGHT = 50;
    private static final int SEEDED_ORDERS = 12;
    private static final double WAVE_PERIOD_S = 120;
    private static final double WAVE_AMPLITUDE = 0.6;
    private static final Duration SPIKE_ON = Duration.ofSeconds(10);
    private static final Duration SPIKE_OFF = Duration.ofSeconds(20);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);

    private static final String HEALTHY = "GET /orders/{id}";

    /** Endpoint and its share of the traffic in percent; the healthy endpoint gets the rest. */
    private record Weighted(String endpoint, int percent) {
    }

    private static final List<Weighted> ANTI_PATTERNS = List.of(
            new Weighted("GET /orders", 12),
            new Weighted("GET /products", 8),
            new Weighted("GET /orders/{id}/repeated", 6),
            new Weighted("POST /import?count=60&rollback=true", 6),
            new Weighted("GET /products/raw", 4));

    private static final Weighted SLOW_QUERY = new Weighted("GET /slow?ms=600", 10);

    private static final class Stats {
        private final AtomicInteger errors = new AtomicInteger();
        private final ConcurrentLinkedQueue<Long> latenciesMs = new ConcurrentLinkedQueue<>();
    }

    /** The analyzer's counters, read from the demo's actuator. Missing meters read as 0. */
    private record AnalyzerSnapshot(double dropped, double analyzed, double evicted, double eventsProcessed,
                                    double lagTotal, String lagUnit, Map<String, Double> detectionsByType) {
    }

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final ObjectMapper json = new ObjectMapper();
    private final Semaphore inFlight = new Semaphore(MAX_IN_FLIGHT);
    private final Map<String, Stats> statsByEndpoint = Collections.synchronizedMap(new TreeMap<>());
    private final String baseUrl;
    private final AtomicInteger skipped = new AtomicInteger();
    /** Why requests failed: an HTTP status or the client's exception, e.g. a connection reset under load. */
    private final Map<String, AtomicInteger> errorKinds = new ConcurrentHashMap<>();

    private DemoTraffic(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public static void main(String[] args) throws InterruptedException {
        Map<String, String> options = parse(args);
        String scenario = options.getOrDefault("scenario", "mix");
        int seconds = Integer.parseInt(options.getOrDefault("seconds", switch (scenario) {
            case "mix", "slow" -> "300";
            case "spike" -> "120";
            default -> "60";
        }));
        double rps = Double.parseDouble(options.getOrDefault("rps", "10"));
        int concurrency = Integer.parseInt(options.getOrDefault("concurrency", "100"));
        int queries = Integer.parseInt(options.getOrDefault("queries", "2000"));
        String baseUrl = options.getOrDefault("baseUrl", "http://localhost:8080");
        if (seconds <= 0 || rps <= 0 || concurrency <= 0 || queries <= 0) {
            fail("seconds, rps, concurrency and queries must be positive");
        }

        DemoTraffic traffic = new DemoTraffic(baseUrl);
        String problem = traffic.checkDemoIsRunning();
        if (problem != null) {
            fail("The demo app is not available at " + baseUrl + " (" + problem + "). "
                    + "Start it first, e.g. ./gradlew bootTestRun");
        }

        AnalyzerSnapshot before = traffic.analyzerSnapshot();
        long start = System.nanoTime();
        long end = start + TimeUnit.SECONDS.toNanos(seconds);
        switch (scenario) {
            case "mix" -> {
                System.out.printf("mix: about %.1f req/s to %s for %d s%n", rps, baseUrl, seconds);
                traffic.openLoop(rps, end, DemoTraffic::pickMix);
            }
            case "slow" -> {
                System.out.printf("slow: about %.1f req/s, %d%% with a 600 ms query, for %d s%n",
                        rps, SLOW_QUERY.percent(), seconds);
                traffic.openLoop(rps, end, DemoTraffic::pickSlow);
            }
            case "burst" -> {
                System.out.printf("burst: %d clients without pause for %d s%n", concurrency, seconds);
                traffic.closedLoop(concurrency, end, DemoTraffic::pickMix);
            }
            case "spike" -> {
                System.out.printf("spike: %d clients for %d s, then %d s idle, for %d s%n", concurrency,
                        SPIKE_ON.toSeconds(), SPIKE_OFF.toSeconds(), seconds);
                traffic.spikes(concurrency, end);
            }
            case "flood" -> {
                System.out.printf("flood: %d clients, %d queries per request, for %d s%n",
                        concurrency, queries, seconds);
                String flood = "GET /flood?queries=" + queries;
                traffic.closedLoop(concurrency, end, () -> flood);
            }
            default -> fail("Unknown scenario '" + scenario + "': use mix, burst, spike, flood or slow");
        }
        double elapsedS = (System.nanoTime() - start) / 1e9;
        traffic.printSummary(elapsedS);
        traffic.printAnalyzerChange(before);
    }

    private static Map<String, String> parse(String[] args) {
        Map<String, String> options = new HashMap<>();
        for (String arg : args) {
            int equals = arg.indexOf('=');
            if (equals <= 0) {
                fail("Arguments are key=value pairs, got '" + arg + "'");
            }
            String value = arg.substring(equals + 1);
            if (!value.isBlank()) {
                options.put(arg.substring(0, equals), value);
            }
        }
        return options;
    }

    private static void fail(String message) {
        System.err.println(message);
        System.exit(1);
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

    /** Requests at a set rate that follows a wave, whether or not earlier ones were answered. */
    private void openLoop(double rps, long end, Supplier<String> picker) throws InterruptedException {
        long start = System.nanoTime();
        long nextRequest = start;
        while (nextRequest < end) {
            TimeUnit.NANOSECONDS.sleep(nextRequest - System.nanoTime());
            sendAsync(picker.get());

            double elapsedS = (nextRequest - start) / 1e9;
            double rate = rps * (1 + WAVE_AMPLITUDE * Math.sin(2 * Math.PI * elapsedS / WAVE_PERIOD_S));
            nextRequest += (long) (1e9 / rate);
        }
        // Every permit is back once the last response has arrived.
        inFlight.tryAcquire(MAX_IN_FLIGHT, REQUEST_TIMEOUT.toSeconds() + 1, TimeUnit.SECONDS);
    }

    /** {@code concurrency} clients, each sending its next request as soon as the last one is answered. */
    private void closedLoop(int concurrency, long end, Supplier<String> picker) {
        try (ExecutorService clients = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < concurrency; i++) {
                clients.submit(() -> {
                    while (System.nanoTime() < end && !Thread.currentThread().isInterrupted()) {
                        sendBlocking(picker.get());
                    }
                });
            }
        } // close() waits for every client to finish
    }

    private void spikes(int concurrency, long end) throws InterruptedException {
        while (System.nanoTime() < end) {
            long spikeEnd = Math.min(end, System.nanoTime() + SPIKE_ON.toNanos());
            closedLoop(concurrency, spikeEnd, DemoTraffic::pickMix);
            long idle = Math.min(end - System.nanoTime(), SPIKE_OFF.toNanos());
            if (idle > 0) {
                TimeUnit.NANOSECONDS.sleep(idle);
            }
        }
    }

    private static String pickMix() {
        return pick(ANTI_PATTERNS);
    }

    private static String pickSlow() {
        List<Weighted> withSlow = new ArrayList<>(ANTI_PATTERNS);
        withSlow.add(SLOW_QUERY);
        return pick(withSlow);
    }

    private static String pick(List<Weighted> weighted) {
        int roll = ThreadLocalRandom.current().nextInt(100);
        for (Weighted candidate : weighted) {
            roll -= candidate.percent();
            if (roll < 0) {
                return candidate.endpoint();
            }
        }
        return HEALTHY;
    }

    private void sendAsync(String endpoint) {
        // Skip instead of queueing: a slow demo must not make this tool pile up requests.
        if (!inFlight.tryAcquire()) {
            skipped.incrementAndGet();
            return;
        }
        Stats stats = statsByEndpoint.computeIfAbsent(endpoint, key -> new Stats());
        long startedAt = System.nanoTime();
        client.sendAsync(request(endpoint), HttpResponse.BodyHandlers.discarding())
                .whenComplete((response, error) -> {
                    String errorKind = error != null ? describe(error) : statusError(response.statusCode());
                    record(stats, startedAt, errorKind);
                    inFlight.release();
                });
    }

    private void sendBlocking(String endpoint) {
        Stats stats = statsByEndpoint.computeIfAbsent(endpoint, key -> new Stats());
        long startedAt = System.nanoTime();
        try {
            int status = client.send(request(endpoint), HttpResponse.BodyHandlers.discarding()).statusCode();
            record(stats, startedAt, statusError(status));
        } catch (IOException e) {
            record(stats, startedAt, describe(e));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** @param errorKind why the request failed, or {@code null} if it succeeded */
    private void record(Stats stats, long startedAt, String errorKind) {
        stats.latenciesMs.add(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt));
        if (errorKind != null) {
            stats.errors.incrementAndGet();
            errorKinds.computeIfAbsent(errorKind, key -> new AtomicInteger()).incrementAndGet();
        }
    }

    private static String statusError(int status) {
        return status == 200 ? null : "HTTP " + status;
    }

    private static String describe(Throwable error) {
        Throwable cause = error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
        return cause.getClass().getSimpleName();
    }

    private HttpRequest request(String endpoint) {
        String[] methodAndPath = endpoint.split(" ");
        long orderId = ThreadLocalRandom.current().nextInt(SEEDED_ORDERS) + 1;
        String path = methodAndPath[1].replace("{id}", String.valueOf(orderId));
        return HttpRequest.newBuilder(URI.create(baseUrl + "/api/demo" + path))
                .method(methodAndPath[0], HttpRequest.BodyPublishers.noBody())
                .timeout(REQUEST_TIMEOUT)
                .build();
    }

    private AnalyzerSnapshot analyzerSnapshot() throws InterruptedException {
        Map<String, Double> detections = new TreeMap<>();
        JsonNode detectionMeter = actuatorMetric("sqlanalyzer.detections", null);
        if (detectionMeter != null) {
            for (JsonNode tag : detectionMeter.path("availableTags")) {
                if (tag.path("tag").asText().equals("type")) {
                    for (JsonNode type : tag.path("values")) {
                        detections.put(type.asText(), statistic(
                                actuatorMetric("sqlanalyzer.detections", "type:" + type.asText()), "COUNT"));
                    }
                }
            }
        }
        JsonNode lag = actuatorMetric("sqlanalyzer.analysis.lag", null);
        return new AnalyzerSnapshot(
                statistic(actuatorMetric("sqlanalyzer.queue.dropped", null), "COUNT"),
                statistic(actuatorMetric("sqlanalyzer.requests.analyzed", null), "COUNT"),
                statistic(actuatorMetric("sqlanalyzer.requests.evicted", null), "COUNT"),
                statistic(lag, "COUNT"),
                statistic(lag, "TOTAL_TIME"),
                // The unit depends on the registry, e.g. milliseconds for OTLP, seconds for Prometheus.
                lag == null ? "" : lag.path("baseUnit").asText(""),
                detections);
    }

    /** @return the actuator's description of a meter, or {@code null} if it is not available */
    private JsonNode actuatorMetric(String name, String tag) throws InterruptedException {
        String query = tag == null ? "" : "?tag=" + tag;
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/actuator/metrics/" + name + query))
                .timeout(REQUEST_TIMEOUT)
                .build();
        try {
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            return response.statusCode() == 200 ? json.readTree(response.body()) : null;
        } catch (IOException e) {
            return null;
        }
    }

    private static double statistic(JsonNode meter, String statistic) {
        if (meter != null) {
            for (JsonNode measurement : meter.path("measurements")) {
                if (measurement.path("statistic").asText().equals(statistic)) {
                    return measurement.path("value").asDouble();
                }
            }
        }
        return 0;
    }

    private void printSummary(double elapsedS) {
        System.out.printf("%n%-36s %8s %8s %8s %8s%n", "endpoint", "requests", "errors", "p95 ms", "max ms");
        Stats total = new Stats();
        statsByEndpoint.forEach((endpoint, stats) -> {
            printRow(endpoint, stats);
            total.errors.addAndGet(stats.errors.get());
            total.latenciesMs.addAll(stats.latenciesMs);
        });
        printRow("total", total);
        System.out.printf("%.0f req/s on average over %.0f s%n", total.latenciesMs.size() / elapsedS, elapsedS);
        errorKinds.forEach((kind, count) -> System.out.printf("%d errors: %s%n", count.get(), kind));
        if (skipped.get() > 0) {
            System.out.printf("%d requests skipped: %d were already in flight%n", skipped.get(), MAX_IN_FLIGHT);
        }
    }

    private static void printRow(String name, Stats stats) {
        List<Long> sorted = stats.latenciesMs.stream().sorted().toList();
        long p95 = sorted.isEmpty() ? 0 : sorted.get((int) Math.ceil(sorted.size() * 0.95) - 1);
        long max = sorted.isEmpty() ? 0 : sorted.getLast();
        System.out.printf("%-36s %8d %8d %8d %8d%n", name, sorted.size(), stats.errors.get(), p95, max);
    }

    /**
     * Prints what the analyzer did during the run. Workers may still be draining the queue, so
     * processed and analyzed can grow for a while after this.
     */
    private void printAnalyzerChange(AnalyzerSnapshot before) throws InterruptedException {
        AnalyzerSnapshot after = analyzerSnapshot();
        Map<String, Double> lines = new LinkedHashMap<>();
        double processed = after.eventsProcessed() - before.eventsProcessed();
        lines.put("events processed", processed);
        lines.put("events dropped (queue full)", after.dropped() - before.dropped());
        lines.put("requests analyzed", after.analyzed() - before.analyzed());
        // Eviction happens 5 minutes after the cause, so this can belong to an earlier run.
        lines.put("requests evicted (from 5+ min ago)", after.evicted() - before.evicted());
        after.detectionsByType().forEach((type, count) ->
                lines.put("detections " + type, count - before.detectionsByType().getOrDefault(type, 0.0)));

        System.out.printf("%nAnalyzer during the run (from /actuator/metrics):%n");
        lines.forEach((name, value) -> System.out.printf("  %-36s %10.0f%n", name, value));
        if (processed > 0) {
            System.out.printf("  %-36s %10.1f %s%n", "average analysis lag (queue wait)",
                    (after.lagTotal() - before.lagTotal()) / processed, after.lagUnit());
        }
        if (after.dropped() > before.dropped()) {
            System.out.println("  Events were dropped: findings for this run are incomplete. Requests whose end"
                    + " marker was dropped are evicted unanalyzed after 5 minutes.");
        }
    }
}
