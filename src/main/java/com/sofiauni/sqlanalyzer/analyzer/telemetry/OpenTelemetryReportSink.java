package com.sofiauni.sqlanalyzer.analyzer.telemetry;

import com.sofiauni.sqlanalyzer.analyzer.model.Recommendation;
import com.sofiauni.sqlanalyzer.analyzer.report.ReportSink;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.function.Supplier;

/**
 * Exports each recommendation as an OpenTelemetry span named {@value #SPAN_NAME}. When the
 * recommendation carries the originating request's {@link TraceContext}, the span becomes a child
 * of that request's span, so the advice shows up inside the request's trace. Otherwise (aggregate
 * detections) it is a root span.
 * <p>
 * Runs on the cold path. Ending the span only hands it to the SDK's span processor; the network
 * export happens asynchronously there.
 */
public class OpenTelemetryReportSink implements ReportSink {

    public static final String SPAN_NAME = "sqlanalyzer.recommendation";
    public static final String INSTRUMENTATION_SCOPE = "com.sofiauni.sqlanalyzer";

    static final AttributeKey<String> TYPE = AttributeKey.stringKey("sqlanalyzer.type");
    static final AttributeKey<String> SEVERITY = AttributeKey.stringKey("sqlanalyzer.severity");
    static final AttributeKey<String> REQUEST_ID = AttributeKey.stringKey("sqlanalyzer.request_id");
    static final AttributeKey<String> DESCRIPTION = AttributeKey.stringKey("sqlanalyzer.description");
    static final AttributeKey<String> SUGGESTED_ACTION = AttributeKey.stringKey("sqlanalyzer.suggested_action");
    static final AttributeKey<List<String>> SAMPLE_SQL = AttributeKey.stringArrayKey("sqlanalyzer.sample_sql");

    private static final Logger LOG = LoggerFactory.getLogger(OpenTelemetryReportSink.class);

    private final Supplier<OpenTelemetry> openTelemetry;
    private volatile Tracer tracer;

    /**
     * @param openTelemetry resolved lazily on the first export, so the application's SDK is fully
     *                      initialised by then
     */
    public OpenTelemetryReportSink(Supplier<OpenTelemetry> openTelemetry) {
        this.openTelemetry = openTelemetry;
    }

    @Override
    public void export(Recommendation recommendation) {
        try {
            SpanBuilder builder = tracer().spanBuilder(SPAN_NAME)
                    .setSpanKind(SpanKind.INTERNAL)
                    .setStartTimestamp(recommendation.createdAt())
                    .setAttribute(TYPE, recommendation.type().name())
                    .setAttribute(SEVERITY, recommendation.severity().name())
                    .setAttribute(DESCRIPTION, recommendation.description())
                    .setAttribute(SUGGESTED_ACTION, recommendation.suggestedAction())
                    .setAttribute(SAMPLE_SQL, recommendation.sampleSql());
            if (recommendation.requestId() != null) {
                builder.setAttribute(REQUEST_ID, recommendation.requestId());
            }

            TraceContext trace = recommendation.trace();
            if (trace != null) {
                SpanContext parent = SpanContext.createFromRemoteParent(
                        trace.traceId(),
                        trace.spanId(),
                        trace.sampled() ? TraceFlags.getSampled() : TraceFlags.getDefault(),
                        TraceState.getDefault());
                builder.setParent(Context.root().with(Span.wrap(parent)));
            } else {
                builder.setNoParent();
            }

            builder.startSpan().end();
        } catch (RuntimeException e) {
            LOG.warn("SQL analyzer failed to export a recommendation span [error={}]", e.toString());
        }
    }

    private Tracer tracer() {
        Tracer current = tracer;
        if (current == null) {
            current = openTelemetry.get().getTracer(INSTRUMENTATION_SCOPE);
            tracer = current;
        }
        return current;
    }
}
