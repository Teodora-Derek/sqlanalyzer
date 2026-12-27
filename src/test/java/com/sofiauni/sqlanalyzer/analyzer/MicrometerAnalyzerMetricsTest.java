package com.sofiauni.sqlanalyzer.analyzer;

import com.sofiauni.sqlanalyzer.analyzer.metrics.MicrometerAnalyzerMetrics;
import com.sofiauni.sqlanalyzer.analyzer.pipeline.EventQueue;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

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

    @Test
    void analyzerLoadIsExposedAsLagTimerAndRequestCounters() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MicrometerAnalyzerMetrics metrics = new MicrometerAnalyzerMetrics(registry, new EventQueue(1));

        metrics.recordEventProcessed(TimeUnit.MILLISECONDS.toNanos(5));
        metrics.recordEventProcessed(TimeUnit.MILLISECONDS.toNanos(20));
        metrics.recordRequestAnalyzed();
        metrics.recordRequestsEvicted(3);
        metrics.recordRequestsEvicted(0);

        Timer lag = registry.get("sqlanalyzer.analysis.lag").timer();
        assertThat(lag.count()).isEqualTo(2);
        assertThat(lag.max(TimeUnit.MILLISECONDS)).isEqualTo(20);
        assertThat(registry.get("sqlanalyzer.requests.analyzed").counter().count()).isEqualTo(1);
        assertThat(registry.get("sqlanalyzer.requests.evicted").counter().count()).isEqualTo(3);
    }
}
