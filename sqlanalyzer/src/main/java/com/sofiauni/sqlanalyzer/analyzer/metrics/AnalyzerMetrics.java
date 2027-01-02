package com.sofiauni.sqlanalyzer.analyzer.metrics;

import com.sofiauni.sqlanalyzer.analyzer.model.DetectionType;
import com.sofiauni.sqlanalyzer.analyzer.model.Severity;

/**
 * Metrics abstraction so the core has no hard dependency on Micrometer. A no-op implementation
 * is used unless a {@code MeterRegistry} is present (section 4.6). Every method is called on the
 * analysis workers, never on the request thread.
 */
public interface AnalyzerMetrics {

    void recordDetection(DetectionType type, Severity severity);

    /** @param lagNanos time from capturing the query on the request thread to processing it */
    default void recordEventProcessed(long lagNanos) {
    }

    /** A request window was closed and handed to the detectors. */
    default void recordRequestAnalyzed() {
    }

    /** @param count request windows discarded unanalyzed because they stayed idle too long */
    default void recordRequestsEvicted(int count) {
    }
}
