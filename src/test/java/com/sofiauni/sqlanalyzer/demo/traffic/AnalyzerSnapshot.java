package com.sofiauni.sqlanalyzer.demo.traffic;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * The analyzer's counters at one moment, read from the demo's actuator. They count from the start of the demo, so a run
 * is the difference between two snapshots. Missing meters read as 0.
 */
record AnalyzerSnapshot(double dropped, double analyzed, double evicted, double eventsProcessed,
                        double lagTotal, String lagUnit, Map<String, Double> detectionsByType) {

    private static final ObjectMapper JSON = new ObjectMapper();

    static AnalyzerSnapshot read(HttpClient client, String baseUrl) throws InterruptedException {

        Map<String, Double> detections = new TreeMap<>();

        JsonNode detectionMeter = metric(client, baseUrl, "sqlanalyzer.detections");
        if (detectionMeter != null) {
            for (JsonNode tag : detectionMeter.path("availableTags")) {
                if (tag.path("tag").asText().equals("type")) {
                    for (JsonNode type : tag.path("values")) {
                        detections.put(type.asText(), statistic(metric(client, baseUrl,
                                "sqlanalyzer.detections?tag=type:" + type.asText()), "COUNT"));
                    }
                }
            }
        }

        JsonNode lag = metric(client, baseUrl, "sqlanalyzer.analysis.lag");

        return new AnalyzerSnapshot(
                statistic(metric(client, baseUrl, "sqlanalyzer.queue.dropped"), "COUNT"),
                statistic(metric(client, baseUrl, "sqlanalyzer.requests.analyzed"), "COUNT"),
                statistic(metric(client, baseUrl, "sqlanalyzer.requests.evicted"), "COUNT"),
                statistic(lag, "COUNT"),
                statistic(lag, "TOTAL_TIME"),
                // The unit depends on the registry, e.g. milliseconds for OTLP, seconds for Prometheus.
                lag == null ? "" : lag.path("baseUnit").asText(""),
                detections);
    }

    /**
     * @return the actuator's description of a meter, or {@code null} if it is not available
     */
    private static JsonNode metric(HttpClient client, String baseUrl, String nameAndQuery)
            throws InterruptedException {

        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/actuator/metrics/" + nameAndQuery))
                .timeout(LoadGenerator.REQUEST_TIMEOUT)
                .build();

        try {
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            return response.statusCode() == 200 ? JSON.readTree(response.body()) : null;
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

    /**
     * Prints what the analyzer did between {@code before} and this snapshot. Workers may still be draining the queue,
     * so processed and analyzed can grow for a while after this.
     */
    void printChangeSince(AnalyzerSnapshot before) {

        Map<String, Double> lines = new LinkedHashMap<>();
        double processed = eventsProcessed - before.eventsProcessed;

        lines.put("events processed", processed);
        lines.put("events dropped (queue full)", dropped - before.dropped);
        lines.put("requests analyzed", analyzed - before.analyzed);
        // Eviction happens 5 minutes after the cause, so this can belong to an earlier run.
        lines.put("requests evicted (from 5+ min ago)", evicted - before.evicted);

        detectionsByType.forEach((type, count) ->
                lines.put("detections " + type, count - before.detectionsByType.getOrDefault(type, 0.0)));

        System.out.printf("%nAnalyzer during the run (from /actuator/metrics):%n");
        lines.forEach((name, value) -> System.out.printf("  %-36s %10.0f%n", name, value));

        if (processed > 0) {
            System.out.printf("  %-36s %10.1f %s%n", "average analysis lag (queue wait)",
                    (lagTotal - before.lagTotal) / processed, lagUnit);
        }
        if (dropped > before.dropped) {
            System.out.println("  Events were dropped: findings for this run are incomplete. Requests whose end"
                    + " marker was dropped are evicted unanalyzed after 5 minutes.");
        }
    }
}
