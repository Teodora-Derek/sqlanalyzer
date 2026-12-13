package com.sofiauni.sqlanalyzer.analyzer;

import com.sofiauni.sqlanalyzer.analyzer.metrics.MicrometerAnalyzerMetrics;
import com.sofiauni.sqlanalyzer.analyzer.model.Detection;
import com.sofiauni.sqlanalyzer.analyzer.model.DetectionType;
import com.sofiauni.sqlanalyzer.analyzer.model.Recommendation;
import com.sofiauni.sqlanalyzer.analyzer.model.Severity;
import com.sofiauni.sqlanalyzer.analyzer.pipeline.EventQueue;
import com.sofiauni.sqlanalyzer.analyzer.recommendation.RecommendationEngine;
import com.sofiauni.sqlanalyzer.analyzer.report.ReportSink;
import com.sofiauni.sqlanalyzer.analyzer.report.ReportStore;
import com.sofiauni.sqlanalyzer.analyzer.telemetry.TraceContext;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RecommendationEngineTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final MicrometerAnalyzerMetrics metrics = new MicrometerAnalyzerMetrics(registry, new EventQueue(10));

    private static Detection detection(DetectionType type, Severity severity, String sql) {
        return new Detection(type, severity, "req", 1, List.of(sql), "msg", Instant.now());
    }

    @Test
    void detectionCounterIsTaggedByTypeAndSeverity() {
        RecommendationEngine engine = new RecommendationEngine(new ReportStore(10), List.of(), metrics);

        engine.handle(detection(DetectionType.MISSING_PAGINATION, Severity.HIGH, "select a from t"));
        engine.handle(detection(DetectionType.MISSING_PAGINATION, Severity.MEDIUM, "select b from t"));

        assertThat(registry.get("sqlanalyzer.detections")
                .tags("type", "missing_pagination", "severity", "high").counter().count()).isEqualTo(1);
        assertThat(registry.get("sqlanalyzer.detections")
                .tags("type", "missing_pagination", "severity", "medium").counter().count()).isEqualTo(1);
    }

    @Test
    void failingSinkDoesNotStopOtherSinksOrMetric() {
        List<Recommendation> exported = new ArrayList<>();
        ReportSink failing = recommendation -> {
            throw new IllegalStateException("boom");
        };
        RecommendationEngine engine = new RecommendationEngine(new ReportStore(10),
                List.of(failing, exported::add), metrics);
        TraceContext trace = new TraceContext("4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7", true);

        engine.handle(detection(DetectionType.SELECT_STAR, Severity.LOW, "select * from product"), trace);

        assertThat(exported).singleElement().satisfies(r -> assertThat(r.trace()).isEqualTo(trace));
        assertThat(registry.get("sqlanalyzer.detections")
                .tags("type", "select_star", "severity", "low").counter().count()).isEqualTo(1);
    }
}
