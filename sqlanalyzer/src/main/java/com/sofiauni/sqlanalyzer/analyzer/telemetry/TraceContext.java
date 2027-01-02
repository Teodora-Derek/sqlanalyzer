package com.sofiauni.sqlanalyzer.analyzer.telemetry;

/**
 * Identifies the distributed-trace span that was active when a query ran. Plain strings so the
 * model stays free of tracing-library types; captured on the request thread and carried, like
 * {@code requestId}, to the cold path where the request span is already closed.
 *
 * @param traceId hex trace id (32 chars)
 * @param spanId  hex span id (16 chars) of the active span, usually the HTTP server span
 * @param sampled whether the trace was sampled; unsampled traces produce no exported child span
 */
public record TraceContext(String traceId, String spanId, boolean sampled) {
}
