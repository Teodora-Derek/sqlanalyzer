package com.sofiauni.sqlanalyzer.demo.traffic;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Sends traffic to a running demo app, so dashboards have something to show and the analyzer can be observed under
 * load. Run it with {@code ./gradlew demoTraffic -Pscenario=mix}. Arguments are {@code key=value} pairs:
 * <ul>
 *   <li>{@code scenario}: one of
 *     <ul>
 *       <li>{@code mix} (default): a realistic mix at a rate that rises and falls around {@code rps}</li>
 *       <li>{@code burst}: {@code concurrency} clients, each sending its next request as soon as the
 *           last one is answered: the most the demo can take</li>
 *       <li>{@code spike}: {@code burst} for 10 s, then 20 s idle, repeated</li>
 *       <li>{@code flood}: {@code concurrency} clients on requests that run {@code queries} queries each</li>
 *       <li>{@code slow}: {@code mix} plus 10% requests with a 600 ms query</li>
 *     </ul></li>
 *   <li>{@code seconds}: run time; defaults to 300 for mix and slow, 120 for spike, 60 otherwise</li>
 *   <li>{@code rps} (mix, slow; default 10), {@code concurrency} (burst, spike, flood; default 100),
 *       {@code queries} (flood; default 2000), {@code baseUrl} (default http://localhost:8080)</li>
 * </ul>
 * At the end it prints the requests sent per endpoint and what the analyzer did meanwhile.
 */
public final class DemoTraffic {

    private DemoTraffic() {

    }

    public static void main(String[] args) throws InterruptedException {

        Map<String, String> options = parse(args);
        String scenario = options.getOrDefault("scenario", "mix");

        int seconds = Integer.parseInt(options.getOrDefault("seconds", switch (scenario) {
            case "mix", "slow" -> "300";
            case "spike" -> "120";
            default -> "60";
        }));

        double rps = Double.parseDouble(options.getOrDefault("rps", "10"));
        int concurrency = Integer.parseInt(options.getOrDefault("concurrency", "100"));
        int queries = Integer.parseInt(options.getOrDefault("queries", "2000"));
        String baseUrl = options.getOrDefault("baseUrl", "http://localhost:8080");

        if (seconds <= 0 || rps <= 0 || concurrency <= 0 || queries <= 0) {
            fail("seconds, rps, concurrency and queries must be positive");
        }

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .build();

        TrafficStats stats = new TrafficStats();
        LoadGenerator load = new LoadGenerator(client, baseUrl, stats);

        String problem = load.checkDemoIsRunning();
        if (problem != null) {
            fail("The demo app is not available at " + baseUrl + " (" + problem + "). "
                    + "Start it first, e.g. ./gradlew bootTestRun");
        }

        AnalyzerSnapshot before = AnalyzerSnapshot.read(client, baseUrl);
        long start = System.nanoTime();
        long end = start + TimeUnit.SECONDS.toNanos(seconds);

        switch (scenario) {
            case "mix" -> {
                System.out.printf("mix: about %.1f req/s to %s for %d s%n", rps, baseUrl, seconds);
                load.openLoop(rps, end, TrafficMix::pickMix);
            }
            case "slow" -> {
                System.out.printf("slow: about %.1f req/s, %d%% with a 600 ms query, for %d s%n", rps,
                        TrafficMix.SLOW_QUERY.percent(), seconds);
                load.openLoop(rps, end, TrafficMix::pickSlow);
            }
            case "burst" -> {
                System.out.printf("burst: %d clients without pause for %d s%n", concurrency, seconds);
                load.closedLoop(concurrency, end, TrafficMix::pickMix);
            }
            case "spike" -> {
                System.out.printf("spike: %d clients for %d s, then %d s idle, for %d s%n", concurrency,
                        LoadGenerator.SPIKE_ON.toSeconds(), LoadGenerator.SPIKE_OFF.toSeconds(), seconds);
                load.spikes(concurrency, end, TrafficMix::pickMix);
            }
            case "flood" -> {
                System.out.printf("flood: %d clients, %d queries per request, for %d s%n", concurrency, queries,
                        seconds);
                String flood = "GET /flood?queries=" + queries;
                load.closedLoop(concurrency, end, () -> flood);
            }
            default -> fail("Unknown scenario '" + scenario + "': use mix, burst, spike, flood or slow");
        }

        double elapsedS = (System.nanoTime() - start) / 1e9;
        stats.printSummary(elapsedS);

        AnalyzerSnapshot.read(client, baseUrl).printChangeSince(before);
    }

    private static Map<String, String> parse(String[] args) {

        Map<String, String> options = new HashMap<>();
        for (String arg : args) {
            int equals = arg.indexOf('=');
            if (equals <= 0) {
                fail("Arguments are key=value pairs, got '" + arg + "'");
            }

            String value = arg.substring(equals + 1);
            if (!value.isBlank()) {
                options.put(arg.substring(0, equals), value);
            }
        }
        return options;
    }

    private static void fail(String message) {

        System.err.println(message);
        System.exit(1);
    }
}
