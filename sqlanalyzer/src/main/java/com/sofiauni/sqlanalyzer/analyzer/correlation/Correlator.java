package com.sofiauni.sqlanalyzer.analyzer.correlation;

import com.sofiauni.sqlanalyzer.analyzer.detection.DetectionEngine;
import com.sofiauni.sqlanalyzer.analyzer.model.QueryEvent;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Groups queries by their originating {@code requestId} (section 4.4 step 4). When a request
 * window closes it hands the full ordered sequence to the {@link DetectionEngine} and evicts
 * the window. Events without a correlation id are ignored here (they still feed the aggregator).
 *
 * <p>A window can be abandoned: its end marker was dropped by a full queue, or another worker handled
 * the marker before the request's last query. {@link #evictIdleSince} removes such windows.
 */
public class Correlator {

    private final ConcurrentHashMap<String, RequestWindow> activeRequests = new ConcurrentHashMap<>();
    private final DetectionEngine detectionEngine;

    public Correlator(DetectionEngine detectionEngine) {
        this.detectionEngine = detectionEngine;
    }

    public void onEvent(QueryEvent event) {
        String requestId = event.requestId();
        if (requestId == null) {
            return;
        }
        activeRequests.computeIfAbsent(requestId, key -> new RequestWindow()).add(event);
    }

    /** @return whether a window with events existed and was analyzed */
    public boolean onRequestEnd(String requestId) {
        RequestWindow window = activeRequests.remove(requestId);
        if (window == null || window.events.isEmpty()) {
            return false;
        }
        detectionEngine.analyzeRequest(requestId, new ArrayList<>(window.events));
        return true;
    }

    /**
     * Discards windows whose last event was recorded before {@code cutoffMillis} (epoch millis). They
     * are not analyzed, because their data may be partial.
     *
     * @return the number of windows discarded
     */
    public int evictIdleSince(long cutoffMillis) {
        int evicted = 0;
        Iterator<RequestWindow> windows = activeRequests.values().iterator();
        while (windows.hasNext()) {
            if (windows.next().lastEventMillis < cutoffMillis) {
                windows.remove();
                evicted++;
            }
        }
        return evicted;
    }

    private static final class RequestWindow {

        private final Queue<QueryEvent> events = new ConcurrentLinkedQueue<>();
        private volatile long lastEventMillis = System.currentTimeMillis();

        private void add(QueryEvent event) {
            events.add(event);
            lastEventMillis = System.currentTimeMillis();
        }
    }
}
