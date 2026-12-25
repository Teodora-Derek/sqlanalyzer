package com.sofiauni.sqlanalyzer.demo;

import com.sofiauni.sqlanalyzer.analyzer.detection.RequestScopedDetector;
import com.sofiauni.sqlanalyzer.analyzer.model.Detection;
import com.sofiauni.sqlanalyzer.analyzer.model.QueryEvent;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

/**
 * Load-test knob, active only with the {@code stress} profile: a detector that finds nothing and
 * sleeps for a while on every analyzed request. It stands in for a heavy detector catalogue or a
 * slow CPU, so the analysis workers become slower than the demo and the queue can overflow. The
 * {@code DetectionEngine} picks it up like any other {@link RequestScopedDetector} bean.
 */
@Component
@ConditionalOnProperty("demo.stress.analysis-delay-ms")
public class StressAnalysisDelay implements RequestScopedDetector {

    private final Duration delay;

    public StressAnalysisDelay(@Value("${demo.stress.analysis-delay-ms}") long delayMs) {
        this.delay = Duration.ofMillis(delayMs);
    }

    @Override
    public List<Detection> inspect(String requestId, List<QueryEvent> events) {
        try {
            Thread.sleep(delay);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return List.of();
    }
}
