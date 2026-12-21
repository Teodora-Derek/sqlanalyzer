package com.sofiauni.sqlanalyzer.analyzer.telemetry;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;

/**
 * Captures the active OpenTelemetry span. {@link Span#current()} is a ThreadLocal context lookup,
 * so this is safe on the hot path. Works with the OpenTelemetry Java agent and with
 * {@code micrometer-tracing-bridge-otel}, which both keep the server span in the OTel context.
 */
public class OpenTelemetryTraceContextCapture implements TraceContextCapture {

    @Override
    public TraceContext current() {
        SpanContext spanContext = Span.current().getSpanContext();
        if (!spanContext.isValid()) {
            return null;
        }
        return new TraceContext(spanContext.getTraceId(), spanContext.getSpanId(), spanContext.isSampled());
    }
}
