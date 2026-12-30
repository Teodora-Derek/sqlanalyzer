package com.sofiauni.sqlanalyzer.analyzer.telemetry;

import com.sofiauni.sqlanalyzer.analyzer.model.DetectionType;
import com.sofiauni.sqlanalyzer.analyzer.model.Recommendation;
import com.sofiauni.sqlanalyzer.analyzer.model.Severity;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.testing.junit5.OpenTelemetryExtension;
import io.opentelemetry.sdk.trace.data.SpanData;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class OpenTelemetryReportSinkTest {

    @RegisterExtension
    static final OpenTelemetryExtension otel = OpenTelemetryExtension.create();

    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String SPAN_ID = "00f067aa0ba902b7";

    private final OpenTelemetryReportSink sink = new OpenTelemetryReportSink(otel::getOpenTelemetry);

    private static Recommendation recommendation(String requestId, TraceContext trace) {
        return new Recommendation(DetectionType.N_PLUS_ONE, Severity.HIGH, requestId,
                "N+1 query pattern", "Use JOIN FETCH",
                List.of("select * from order_item where order_id = ?"), Instant.now(), trace);
    }

    @Test
    void whenTraceContextPresent_thenSpanIsChildOfRequestSpan() {
        sink.export(recommendation("req-1", new TraceContext(TRACE_ID, SPAN_ID, true)));

        List<SpanData> spans = otel.getSpans();
        assertThat(spans).hasSize(1);
        SpanData span = spans.get(0);
        assertThat(span.getName()).isEqualTo(OpenTelemetryReportSink.SPAN_NAME);
        assertThat(span.getTraceId()).isEqualTo(TRACE_ID);
        assertThat(span.getParentSpanId()).isEqualTo(SPAN_ID);
        assertThat(span.getInstrumentationScopeInfo().getName())
                .isEqualTo(OpenTelemetryReportSink.INSTRUMENTATION_SCOPE);
        assertThat(span.getAttributes().get(OpenTelemetryReportSink.TYPE)).isEqualTo("N_PLUS_ONE");
        assertThat(span.getAttributes().get(OpenTelemetryReportSink.SEVERITY)).isEqualTo("HIGH");
        assertThat(span.getAttributes().get(OpenTelemetryReportSink.REQUEST_ID)).isEqualTo("req-1");
        assertThat(span.getAttributes().get(OpenTelemetryReportSink.DESCRIPTION)).isEqualTo("N+1 query pattern");
        assertThat(span.getAttributes().get(OpenTelemetryReportSink.SUGGESTED_ACTION)).isEqualTo("Use JOIN FETCH");
        assertThat(span.getAttributes().get(OpenTelemetryReportSink.SAMPLE_SQL))
                .containsExactly("select * from order_item where order_id = ?");
    }

    @Test
    void whenNoTraceContext_thenRootSpanWithoutRequestId() {
        sink.export(recommendation(null, null));

        List<SpanData> spans = otel.getSpans();
        assertThat(spans).hasSize(1);
        SpanData span = spans.get(0);
        assertThat(span.getParentSpanContext().isValid()).isFalse();
        assertThat(span.getTraceId()).isNotEqualTo(TRACE_ID);
        assertThat(span.getAttributes().get(OpenTelemetryReportSink.REQUEST_ID)).isNull();
    }

    @Test
    void whenParentNotSampled_thenNoSpanExported() {
        sink.export(recommendation("req-1", new TraceContext(TRACE_ID, SPAN_ID, false)));

        assertThat(otel.getSpans()).isEmpty();
    }

    @Test
    void captureReturnsActiveSpanOnlyInsideItsScope() {
        OpenTelemetryTraceContextCapture capture = new OpenTelemetryTraceContextCapture();
        assertThat(capture.current()).isNull();

        Span span = otel.getOpenTelemetry().getTracer("test").spanBuilder("GET /orders").startSpan();
        try (Scope ignored = span.makeCurrent()) {
            TraceContext captured = capture.current();
            assertThat(captured).isNotNull();
            assertThat(captured.traceId()).isEqualTo(span.getSpanContext().getTraceId());
            assertThat(captured.spanId()).isEqualTo(span.getSpanContext().getSpanId());
            assertThat(captured.sampled()).isTrue();
        } finally {
            span.end();
        }
        assertThat(capture.current()).isNull();
    }
}
