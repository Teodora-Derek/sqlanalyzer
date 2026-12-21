package com.sofiauni.sqlanalyzer.analyzer.recommendation;

import com.sofiauni.sqlanalyzer.analyzer.metrics.AnalyzerMetrics;
import com.sofiauni.sqlanalyzer.analyzer.model.Detection;
import com.sofiauni.sqlanalyzer.analyzer.model.DetectionType;
import com.sofiauni.sqlanalyzer.analyzer.model.Recommendation;
import com.sofiauni.sqlanalyzer.analyzer.report.ReportSink;
import com.sofiauni.sqlanalyzer.analyzer.report.ReportStore;
import com.sofiauni.sqlanalyzer.analyzer.telemetry.TraceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Turns a {@link Detection} into an actionable {@link Recommendation} (section 4.6), stores it,
 * and exports it to every registered {@link ReportSink}. The same finding is reported at most once per
 * window to avoid flooding the report, but the metric counts every detection.
 */
public class RecommendationEngine {

    private static final long DEDUP_WINDOW_MS = 60_000;

    private static final Logger LOG = LoggerFactory.getLogger(RecommendationEngine.class);

    private final ReportStore reportStore;
    private final List<ReportSink> reportSinks;
    private final AnalyzerMetrics metrics;
    private final LongSupplier clockMillis;
    private final Map<String, Long> recentlyEmitted = new ConcurrentHashMap<>();

    public RecommendationEngine(ReportStore reportStore, List<ReportSink> reportSinks, AnalyzerMetrics metrics) {
        this(reportStore, reportSinks, metrics, System::currentTimeMillis);
    }

    /** @param clockMillis current time in milliseconds; lets tests control the deduplication window */
    public RecommendationEngine(ReportStore reportStore, List<ReportSink> reportSinks, AnalyzerMetrics metrics,
                                LongSupplier clockMillis) {
        this.reportStore = reportStore;
        this.reportSinks = List.copyOf(reportSinks);
        this.metrics = metrics;
        this.clockMillis = clockMillis;
    }

    public void handle(Detection detection) {
        handle(detection, null);
    }

    /**
     * @param trace the originating request's trace context, or {@code null} (aggregate detections,
     *              or no tracing library)
     */
    public void handle(Detection detection, TraceContext trace) {
        metrics.recordDetection(detection.type(), detection.severity());
        if (isDuplicate(detection)) {
            return;
        }

        Advice advice = adviceFor(detection.type());
        Recommendation recommendation = new Recommendation(
                detection.type(),
                detection.severity(),
                detection.requestId(),
                advice.description(),
                advice.action(),
                detection.sampleSql(),
                Instant.now(),
                trace
        );

        reportStore.add(recommendation);
        for (ReportSink sink : reportSinks) {
            exportTo(sink, recommendation);
        }
    }

    /** One failing sink must not stop the other sinks. */
    private static void exportTo(ReportSink sink, Recommendation recommendation) {
        try {
            sink.export(recommendation);
        } catch (RuntimeException e) {
            LOG.warn("SQL analyzer report sink failed [sink={}, error={}]",
                    sink.getClass().getName(), e.toString());
        }
    }

    /**
     * The window starts when a finding is emitted and repeats do not extend it, so a constant problem
     * is reported again once per window.
     */
    private boolean isDuplicate(Detection detection) {
        String key = detection.type() + "|" + String.join(";", detection.sampleSql());
        long now = clockMillis.getAsLong();
        // A flag, not "returned value == now": two workers can call this in the same millisecond.
        boolean[] emitted = {false};
        recentlyEmitted.compute(key, (k, previous) -> {
            if (previous != null && now - previous < DEDUP_WINDOW_MS) {
                return previous;
            }
            emitted[0] = true;
            return now;
        });
        if (emitted[0]) {
            // Must stay outside compute(): changing the map inside the lambda can throw
            // IllegalStateException ("Recursive update") or deadlock the workers.
            recentlyEmitted.values().removeIf(emittedAt -> now - emittedAt >= DEDUP_WINDOW_MS);
        }
        return !emitted[0];
    }

    private record Advice(String description, String action) {
    }

    private Advice adviceFor(DetectionType type) {
        return switch (type) {
            case N_PLUS_ONE -> new Advice(
                    "N+1 query pattern: an association is loaded one row at a time.",
                    "Use JOIN FETCH, @EntityGraph or batch fetching to load the association in a single query.");
            case REPEATED_QUERY -> new Advice(
                    "The same query is executed multiple times within one request.",
                    "Cache the result at request scope or rely on the first-level (persistence) cache.");
            case MISSING_PAGINATION -> new Advice(
                    "A SELECT returns an unbounded result set.",
                    "Add pagination using LIMIT/OFFSET or keyset pagination.");
            case SELECT_STAR -> new Advice(
                    "Query uses SELECT * and retrieves all columns.",
                    "Project only the columns you need into an explicit DTO.");
            case LONG_RUNNING_QUERY -> new Advice(
                    "Query p95 latency exceeds the configured threshold.",
                    "Inspect the query plan; review indexes, statistics and the query shape.");
            case BULK_INSTEAD_OF_BATCH -> new Advice(
                    "Many identical write statements are executed individually.",
                    "Use JDBC batch updates or a bulk insert.");
            case TRANSACTION_SPAN_ANOMALY -> new Advice(
                    "A transaction spans an unusually large number of statements.",
                    "Consider splitting the transaction; avoid holding it open across many operations.");
        };
    }
}
