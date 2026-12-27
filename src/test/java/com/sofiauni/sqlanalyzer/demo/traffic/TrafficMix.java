package com.sofiauni.sqlanalyzer.demo.traffic;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Decides which endpoint the next request goes to: mostly the healthy one, the rest anti-patterns.
 */
final class TrafficMix {

    static final String HEALTHY = "GET /orders/{id}";

    /**
     * Endpoint and its share of the traffic in percent; the healthy endpoint gets the rest.
     */
    record Weighted(String endpoint, int percent) {

    }

    private static final List<Weighted> ANTI_PATTERNS = List.of(
            new Weighted("GET /orders", 12),
            new Weighted("GET /products", 8),
            new Weighted("GET /orders/{id}/repeated", 6),
            new Weighted("POST /import?count=60&rollback=true", 6),
            new Weighted("GET /products/raw", 4));

    static final Weighted SLOW_QUERY = new Weighted("GET /slow?ms=600", 10);

    private TrafficMix() {

    }

    static String pickMix() {

        return pick(ANTI_PATTERNS);
    }

    static String pickSlow() {

        List<Weighted> withSlow = new ArrayList<>(ANTI_PATTERNS);
        withSlow.add(SLOW_QUERY);
        return pick(withSlow);
    }

    /**
     * Rolls 0 to 99 and walks through the shares: 0-11 is the first endpoint, 12-19 the second, ...
     */
    private static String pick(List<Weighted> weighted) {

        int roll = ThreadLocalRandom.current().nextInt(100);

        for (Weighted candidate : weighted) {
            roll -= candidate.percent();
            if (roll < 0) {
                return candidate.endpoint();
            }
        }

        return HEALTHY;
    }
}
