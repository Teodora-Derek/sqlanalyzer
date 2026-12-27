package com.sofiauni.sqlanalyzer.analyzer.metrics;

import com.sofiauni.sqlanalyzer.analyzer.model.DetectionType;
import com.sofiauni.sqlanalyzer.analyzer.model.Severity;
import com.sofiauni.sqlanalyzer.analyzer.pipeline.EventQueue;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Micrometer-backed metrics (section 4.6): detection counters tagged by type and severity, a gauge for
 * queue depth, a counter for dropped events, and the analyzer's own load (analysis lag, requests
 * analyzed and evicted). Only created when a {@code MeterRegistry} bean exists.
 * Detection counters are registered lazily, because one detection type can be reported with more than
 * one severity (e.g. {@code MISSING_PAGINATION}).
 */
public class MicrometerAnalyzerMetrics implements AnalyzerMetrics {

    private final MeterRegistry registry;
    private final Map<String, Counter> detectionCounters = new ConcurrentHashMap<>();
    private final Timer analysisLag;
    private final Counter requestsAnalyzed;
    private final Counter requestsEvicted;

    public MicrometerAnalyzerMetrics(MeterRegistry registry, EventQueue eventQueue) {
        this.registry = registry;
        registry.gauge("sqlanalyzer.queue.size", eventQueue, EventQueue::size);
        FunctionCounter.builder("sqlanalyzer.queue.dropped", eventQueue, EventQueue::droppedCount)
                .description("Number of events dropped because the analyzer queue was full")
                .register(registry);
        analysisLag = Timer.builder("sqlanalyzer.analysis.lag")
                .description("Time from capturing a query to processing it; the count is the number of events processed")
                .publishPercentileHistogram()
                .maximumExpectedValue(Duration.ofSeconds(30))
                .register(registry);
        requestsAnalyzed = Counter.builder("sqlanalyzer.requests.analyzed")
                .description("Request windows closed and handed to the detectors")
                .register(registry);
        requestsEvicted = Counter.builder("sqlanalyzer.requests.evicted")
                .description("Request windows discarded unanalyzed after staying idle too long")
                .register(registry);
    }

    @Override
    public void recordDetection(DetectionType type, Severity severity) {
        String typeTag = type.name().toLowerCase();
        String severityTag = severity.name().toLowerCase();
        detectionCounters
                .computeIfAbsent(typeTag + "|" + severityTag, key -> Counter.builder("sqlanalyzer.detections")
                        .tag("type", typeTag)
                        .tag("severity", severityTag)
                        .description("Number of detections by type and severity")
                        .register(registry))
                .increment();
    }

    @Override
    public void recordEventProcessed(long lagNanos) {
        analysisLag.record(Math.max(0, lagNanos), TimeUnit.NANOSECONDS);
    }

    @Override
    public void recordRequestAnalyzed() {
        requestsAnalyzed.increment();
    }

    @Override
    public void recordRequestsEvicted(int count) {
        if (count > 0) {
            requestsEvicted.increment(count);
        }
    }
}
