package com.sofiauni.sqlanalyzer.analyzer.metrics;

import com.sofiauni.sqlanalyzer.analyzer.model.DetectionType;
import com.sofiauni.sqlanalyzer.analyzer.model.Severity;

public class NoOpAnalyzerMetrics implements AnalyzerMetrics {

    @Override
    public void recordDetection(DetectionType type, Severity severity) {
        // no-op
    }
}
