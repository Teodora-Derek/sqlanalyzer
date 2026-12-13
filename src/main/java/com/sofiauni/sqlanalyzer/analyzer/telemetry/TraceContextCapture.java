package com.sofiauni.sqlanalyzer.analyzer.telemetry;

/**
 * Reads the current trace context on the request thread. Runs on the hot path for every query,
 * so implementations must be cheap: a ThreadLocal read at most, never blocking or I/O.
 */
@FunctionalInterface
public interface TraceContextCapture {

    /** @return the active trace context, or {@code null} if there is none */
    TraceContext current();

    /** A capture that never finds a trace context; used when no tracing library is present. */
    static TraceContextCapture none() {
        return () -> null;
    }
}
