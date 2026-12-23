package com.sofiauni.sqlanalyzer.analyzer.pipeline;

import com.sofiauni.sqlanalyzer.analyzer.aggregation.Aggregator;
import com.sofiauni.sqlanalyzer.analyzer.correlation.Correlator;
import com.sofiauni.sqlanalyzer.analyzer.detection.DetectionEngine;
import com.sofiauni.sqlanalyzer.analyzer.metrics.MicrometerAnalyzerMetrics;
import com.sofiauni.sqlanalyzer.analyzer.model.QueryEvent;
import com.sofiauni.sqlanalyzer.analyzer.model.QueryType;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AnalysisDispatcherTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final EventQueue queue = new EventQueue(10);
    private final DetectionEngine detectionEngine = new DetectionEngine(List.of(), List.of(), null);
    private final AnalysisDispatcher subject = new AnalysisDispatcher(queue, new Correlator(detectionEngine),
            new Aggregator(60_000), detectionEngine, 1, new MicrometerAnalyzerMetrics(registry, queue));

    private static QueryEvent event(String requestId) {
        return new QueryEvent(null, "select 1", "hash", QueryType.SELECT, 1, -1, System.nanoTime(),
                "tx", requestId, null, null);
    }

    @Test
    void processedEventsAndAnalyzedRequestsAreCounted() {
        subject.dispatch(new QueueItem.Query(event("r1")));
        subject.dispatch(new QueueItem.RequestEnd("r1"));
        // An end marker without queries (e.g. a request that ran no SQL) is not an analyzed request.
        subject.dispatch(new QueueItem.RequestEnd("no-queries"));

        assertThat(registry.get("sqlanalyzer.analysis.lag").timer().count()).isEqualTo(1);
        assertThat(registry.get("sqlanalyzer.requests.analyzed").counter().count()).isEqualTo(1);
    }
}
