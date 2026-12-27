package com.sofiauni.sqlanalyzer.analyzer;

import com.sofiauni.sqlanalyzer.analyzer.correlation.Correlator;
import com.sofiauni.sqlanalyzer.analyzer.detection.DetectionEngine;
import com.sofiauni.sqlanalyzer.analyzer.detection.RequestScopedDetector;
import com.sofiauni.sqlanalyzer.analyzer.model.QueryEvent;
import com.sofiauni.sqlanalyzer.analyzer.model.QueryType;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class CorrelatorTest {

    private static final long MINUTE_MS = 60_000;

    /** Request id to the number of events it was analyzed with. */
    private final Map<String, Integer> analyzed = new HashMap<>();
    private final RequestScopedDetector recorder = (requestId, events) -> {
        analyzed.put(requestId, events.size());
        return List.of();
    };
    private final Correlator subject = new Correlator(new DetectionEngine(List.of(recorder), List.of(), null));

    private static QueryEvent event(String requestId) {
        return new QueryEvent(null, "select 1", "hash", QueryType.SELECT, 1, -1, 0, "tx", requestId, null, null);
    }

    /** A cutoff in the future makes every existing window look idle. */
    private void evictEverything() {
        subject.evictIdleSince(System.currentTimeMillis() + MINUTE_MS);
    }

    @Test
    void idleRequestIsEvictedAndNeverAnalyzed() {
        subject.onEvent(event("idle"));

        evictEverything();
        subject.onRequestEnd("idle");

        assertThat(analyzed).isEmpty();
    }

    @Test
    void recentRequestSurvivesEvictionAndIsAnalyzed() {
        subject.onEvent(event("recent"));
        subject.evictIdleSince(System.currentTimeMillis() - MINUTE_MS);
        subject.onEvent(event("recent"));

        subject.onRequestEnd("recent");

        assertThat(analyzed).containsExactly(Map.entry("recent", 2));
    }

    @Test
    void eventArrivingAfterTheEndMarkerIsEvicted() {
        subject.onEvent(event("late"));
        subject.onRequestEnd("late");
        subject.onEvent(event("late"));
        analyzed.clear();

        evictEverything();
        subject.onRequestEnd("late");

        assertThat(analyzed).isEmpty();
    }

    @Test
    void onRequestEndReportsWhetherAWindowWasAnalyzed() {
        subject.onEvent(event("present"));

        assertThat(subject.onRequestEnd("present")).isTrue();
        assertThat(subject.onRequestEnd("present")).isFalse();
        assertThat(subject.onRequestEnd("never-seen")).isFalse();
    }

    @Test
    void evictionReturnsTheNumberOfDiscardedWindows() {
        subject.onEvent(event("a"));
        subject.onEvent(event("b"));

        assertThat(subject.evictIdleSince(System.currentTimeMillis() - MINUTE_MS)).isZero();
        assertThat(subject.evictIdleSince(System.currentTimeMillis() + MINUTE_MS)).isEqualTo(2);
    }
}
