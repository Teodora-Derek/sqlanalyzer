package com.sofiauni.sqlanalyzer.analyzer.model;

import com.sofiauni.sqlanalyzer.analyzer.telemetry.TraceContext;

import java.time.Instant;
import java.util.List;

/**
 * A structured, actionable suggestion derived from a {@link Detection} (section 4.6 "Output").
 * {@code trace} links it to the originating request's trace; null for aggregate detections or
 * when no tracing library is active.
 */
public record Recommendation(
        DetectionType type,
        Severity severity,
        String requestId,
        String description,
        String suggestedAction,
        List<String> sampleSql,
        Instant createdAt,
        TraceContext trace
) {
}
