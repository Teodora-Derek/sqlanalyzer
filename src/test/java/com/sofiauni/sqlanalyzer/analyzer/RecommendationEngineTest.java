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
import org.junit.jupiter.api.Timeout;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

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

    @Test
    void constantFindingIsExportedOncePerWindowButAlwaysCounted() {
        AtomicLong clock = new AtomicLong();
        List<Long> exportedAt = new ArrayList<>();
        RecommendationEngine engine = new RecommendationEngine(new ReportStore(10),
                List.of(recommendation -> exportedAt.add(clock.get())), metrics, clock::get);

        for (long second : new long[]{0, 50, 61, 100}) {
            clock.set(second * 1_000);
            engine.handle(detection(DetectionType.SELECT_STAR, Severity.LOW, "select * from product"));
        }

        assertThat(exportedAt).containsExactly(0L, 61_000L);
        assertThat(registry.get("sqlanalyzer.detections")
                .tags("type", "select_star", "severity", "low").counter().count()).isEqualTo(4);
    }

    @Test
    void differentSqlIsNotDeduplicated() {
        List<Recommendation> exported = new ArrayList<>();
        RecommendationEngine engine = new RecommendationEngine(new ReportStore(10), List.of(exported::add), metrics);

        engine.handle(detection(DetectionType.SELECT_STAR, Severity.LOW, "select * from product"));
        engine.handle(detection(DetectionType.SELECT_STAR, Severity.LOW, "select * from orders"));

        assertThat(exported).hasSize(2);
    }

    /** Also guards the cleanup: changing the map inside compute() can deadlock or throw here. */
    @Test
    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void concurrentWorkersExportEachFindingOncePerWindow() throws Exception {
        int workers = 8;
        int findings = 500;
        AtomicLong clock = new AtomicLong();
        Map<String, Integer> exports = new ConcurrentHashMap<>();
        RecommendationEngine engine = new RecommendationEngine(new ReportStore(10),
                List.of(r -> exports.merge(r.sampleSql().getFirst(), 1, Integer::sum)), metrics, clock::get);

        ExecutorService pool = Executors.newFixedThreadPool(workers);
        try {
            for (int round = 1; round <= 5; round++) {
                CountDownLatch start = new CountDownLatch(1);
                List<Future<?>> running = new ArrayList<>();
                for (int w = 0; w < workers; w++) {
                    running.add(pool.submit(() -> {
                        start.await();
                        for (int i = 0; i < findings; i++) {
                            engine.handle(detection(DetectionType.SELECT_STAR, Severity.LOW, "select * from t" + i));
                        }
                        return null;
                    }));
                }
                start.countDown();
                for (Future<?> worker : running) {
                    worker.get();
                }

                assertThat(exports).hasSize(findings);
                assertThat(exports.values()).containsOnly(round);
                clock.addAndGet(61_000);
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
