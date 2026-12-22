package com.sofiauni.sqlanalyzer.analyzer;

import com.sofiauni.sqlanalyzer.analyzer.metrics.MicrometerAnalyzerMetrics;
import com.sofiauni.sqlanalyzer.analyzer.pipeline.EventQueue;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MicrometerAnalyzerMetricsTest {

    @Test
    void droppedEventsAreExposedAsCounterAndQueueSizeAsGauge() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        EventQueue queue = new EventQueue(1);
        new MicrometerAnalyzerMetrics(registry, queue);

        queue.offerRequestEnd("kept");
        queue.offerRequestEnd("dropped");

        assertThat(registry.get("sqlanalyzer.queue.dropped").functionCounter().count()).isEqualTo(1);
        assertThat(registry.get("sqlanalyzer.queue.size").gauge().value()).isEqualTo(1);
    }
}
