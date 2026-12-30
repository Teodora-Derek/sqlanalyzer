package com.sofiauni.sqlanalyzer.demo.traffic;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Sends the requests, in one of two ways:
 * <ul>
 *   <li>{@link #openLoop}: at a set rate, like users who don't wait for each other. Shows how the demo
 *       behaves at a known load.</li>
 *   <li>{@link #closedLoop}: as fast as the demo answers. Shows the most it can take.</li>
 * </ul>
 */
final class LoadGenerator {

    static final int MAX_IN_FLIGHT = 50;
    static final Duration SPIKE_ON = Duration.ofSeconds(10);
    static final Duration SPIKE_OFF = Duration.ofSeconds(20);
    static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);

    private static final int SEEDED_ORDERS = 12;
    // Chosen to give a visible wave on a dashboard, not derived from anything.
    private static final double WAVE_PERIOD_S = 120;
    private static final double WAVE_AMPLITUDE = 0.6;

    private final HttpClient client;
    private final String baseUrl;
    private final TrafficStats stats;

    /**
     * Limits unanswered requests in {@link #openLoop}, which doesn't wait for answers. Requests in flight = rate x
     * response time, so at 16 req/s the limit is reached only if responses average more than 3 s. {@link #closedLoop}
     * doesn't need it: its number of clients is the limit.
     */
    private final Semaphore inFlight = new Semaphore(MAX_IN_FLIGHT);

    LoadGenerator(HttpClient client, String baseUrl, TrafficStats stats) {

        this.client = client;
        this.baseUrl = baseUrl;
        this.stats = stats;
    }

    /**
     * @return what is wrong, or {@code null} if the demo answers
     */
    String checkDemoIsRunning() throws InterruptedException {

        try {
            int status = client
                    .send(request(TrafficMix.HEALTHY), HttpResponse.BodyHandlers.discarding())
                    .statusCode();

            return status == 200 ? null : "HTTP " + status;
        } catch (IOException e) {
            return e.getClass().getSimpleName();
        }
    }

    /**
     * Requests at a set rate that follows a wave, whether or not earlier ones were answered.
     *
     * <p>The rate is {@code rps * (1 + 0.6 * sin(2 * PI * t / 120))}: with rps = 10 it moves between 4
     * and 16 and repeats every 120 s. It averages {@code rps} only over whole waves; a 60 s run gets just the high half
     * and averages about 1.38 * rps.
     */
    void openLoop(double rps, long end, Supplier<String> picker) throws InterruptedException {

        long start = System.nanoTime();
        long nextRequest = start;

        while (nextRequest < end) {
            // Returns at once if the time has already passed, so a late request is caught up.
            TimeUnit.NANOSECONDS.sleep(nextRequest - System.nanoTime());
            sendAsync(picker.get());

            double elapsedS = (nextRequest - start) / 1e9;
            double rate = rps * (1 + WAVE_AMPLITUDE * Math.sin(2 * Math.PI * elapsedS / WAVE_PERIOD_S));

            // Gap = 1 / rate seconds. Added to the planned time, not to now, so delays don't add up.
            nextRequest += (long) (1e9 / rate);
        }

        // Every permit is back once the last response has arrived.
        inFlight.tryAcquire(MAX_IN_FLIGHT, REQUEST_TIMEOUT.toSeconds() + 1, TimeUnit.SECONDS);
    }

    /**
     * {@code concurrency} clients, each sending its next request as soon as the last one is answered. The rate is a
     * result, not a setting: concurrency / response time. Once more clients no longer raise it, the demo is at its
     * limit and they only wait longer.
     */
    void closedLoop(int concurrency, long end, Supplier<String> picker) {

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

    /**
     * {@link #closedLoop} for {@link #SPIKE_ON}, then nothing for {@link #SPIKE_OFF}, repeated.
     */
    void spikes(int concurrency, long end, Supplier<String> picker) throws InterruptedException {

        while (System.nanoTime() < end) {
            long spikeEnd = Math.min(end, System.nanoTime() + SPIKE_ON.toNanos());
            closedLoop(concurrency, spikeEnd, picker);

            long idle = Math.min(end - System.nanoTime(), SPIKE_OFF.toNanos());
            if (idle > 0) {
                TimeUnit.NANOSECONDS.sleep(idle);
            }
        }
    }

    private void sendAsync(String endpoint) {
        // Skip instead of queueing: a slow demo must not make this tool pile up requests.
        if (!inFlight.tryAcquire()) {
            stats.recordSkipped();
            return;
        }

        long startedAt = System.nanoTime();
        client.sendAsync(request(endpoint), HttpResponse.BodyHandlers.discarding())
                .whenComplete((response, error) -> {
                    if (error != null) {
                        stats.recordFailure(endpoint, startedAt, error);
                    } else {
                        stats.recordResponse(endpoint, startedAt, response.statusCode());
                    }
                    inFlight.release();
                });
    }

    private void sendBlocking(String endpoint) {

        long startedAt = System.nanoTime();
        try {
            int status = client.send(request(endpoint), HttpResponse.BodyHandlers.discarding()).statusCode();
            stats.recordResponse(endpoint, startedAt, status);
        } catch (IOException e) {
            stats.recordFailure(endpoint, startedAt, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * @param endpoint method and path, e.g. {@code GET /orders/{id}}; the id becomes a random order
     */
    private HttpRequest request(String endpoint) {

        String[] methodAndPath = endpoint.split(" ");
        long orderId = ThreadLocalRandom.current().nextInt(SEEDED_ORDERS) + 1;
        String path = methodAndPath[1].replace("{id}", String.valueOf(orderId));

        return HttpRequest.newBuilder(URI.create(baseUrl + "/api/demo" + path))
                .method(methodAndPath[0], HttpRequest.BodyPublishers.noBody())
                .timeout(REQUEST_TIMEOUT)
                .build();
    }
}
