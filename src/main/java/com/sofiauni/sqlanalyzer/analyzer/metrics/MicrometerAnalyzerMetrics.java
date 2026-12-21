package com.sofiauni.sqlanalyzer.analyzer.metrics;

import com.sofiauni.sqlanalyzer.analyzer.model.DetectionType;
import com.sofiauni.sqlanalyzer.analyzer.model.Severity;
import com.sofiauni.sqlanalyzer.analyzer.pipeline.EventQueue;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.MeterRegistry;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Micrometer-backed metrics: detection counters tagged by type and severity, a gauge for queue
 * depth and a counter for dropped events (section 4.6). Only created when a {@code MeterRegistry} bean exists.
 * Counters are registered lazily, because one detection type can be reported with more than one
 * severity (e.g. {@code MISSING_PAGINATION}).
 */
public class MicrometerAnalyzerMetrics implements AnalyzerMetrics {

    private final MeterRegistry registry;
    private final Map<String, Counter> detectionCounters = new ConcurrentHashMap<>();

    public MicrometerAnalyzerMetrics(MeterRegistry registry, EventQueue eventQueue) {
        this.registry = registry;
        registry.gauge("sqlanalyzer.queue.size", eventQueue, EventQueue::size);
        FunctionCounter.builder("sqlanalyzer.queue.dropped", eventQueue, EventQueue::droppedCount)
                .description("Number of events dropped because the analyzer queue was full")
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
}
