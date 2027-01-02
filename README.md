# SQL Analyzer

A reusable **Spring Boot 3.5 / Java 21 auto-configuration library** that detects inefficient
SQL access patterns (N+1, repeated queries, missing pagination, `SELECT *`, long-running queries,
bulk-instead-of-batch writes, oversized transactions) **at runtime**, with near-zero overhead on
the request path.

It is the reference implementation of the method described in the research project
*"Откриване на неефективни SQL заявки към релационни бази данни в микро-услуги"* (section 4,
"Detection Methodology").

A consumer adds the dependency and the analyzer transparently wraps the application `DataSource`.
**No business code changes are required.**

---

## Table of contents

- [Use it in your application](#use-it-in-your-application)
- [The one-sentence version](#the-one-sentence-version)
- [Phase 1: Startup wiring](#phase-1-startup-wiring-what-gets-created)
- [Phase 2: Runtime flow](#phase-2-runtime-flow-what-happens-per-request)
- [Architecture diagram](#architecture-diagram)
- [Most important classes](#most-important-classes)
- [FAQ / deep dive](#faq--deep-dive) (answers your specific questions)
- [Configuration reference](#configuration-reference)
- [Running the demo](#running-the-demo)
  - [Load testing](#load-testing)
- [OpenTelemetry / SigNoz](#opentelemetry--signoz)
- [Known limitations](#known-limitations)

---

## Use it in your application

The repository has two Gradle modules: `sqlanalyzer` is the library, `sqlanalyzer-demo` is a normal
Spring Boot application that uses it.

The library is not published online. Install it in the local Maven repository (`~/.m2`) of your machine:

```bash
./gradlew publishToMavenLocal
```

Then add it to your Spring Boot 3.5 / Java 21 application:

```gradle
repositories {
    mavenLocal()
    mavenCentral()
}

dependencies {
    implementation 'com.sofiauni:sqlanalyzer:0.0.1-SNAPSHOT'
}
```

That is all: no imports and no annotations. At startup the log shows `AnalysisDispatcher started`. After
changing the library, run `publishToMavenLocal` again.

In a web application the findings can also be read over HTTP, at `/api/v1/sqlanalyzer/reports` and
`/summary`. These endpoints are **off by default**. To turn them on:

```properties
sqlanalyzer.report.endpoint-enabled=true
```

> **The endpoints have no login of their own**, and the reports contain SQL with table and column names.
> Plain string and number literals are replaced with `?`, but other values, such as dollar-quoted strings
> or text in SQL comments, can still appear. Before you enable them in an application that others can
> reach, protect `/api/v1/sqlanalyzer/**`, for example with Spring Security or a network rule.
>
> They used to be on by default. An application that already uses them must add the line above;
> without it they return 404.

Do not copy only the jar into the application: its dependency `datasource-proxy` would be missing.

---

## The one-sentence version

A `BeanPostProcessor` secretly wraps your `DataSource`, so every SQL execution notifies a listener
that drops a cheap event into a bounded in-memory queue; background **virtual threads** drain that
queue, group events by HTTP request, run detector rules, and turn hits into recommendations — all
**off the request thread**.

The guiding principle (from Dean & Barroso, *The Tail at Scale*) is that instrumentation overhead
must **never become correlated with the request critical path**. Everything in the design follows
from that one rule.

---

## Phase 1: Startup wiring (what gets created)

The library is discovered purely through Spring Boot auto-configuration — no `@Import`, no consumer
code. Boot reads:

```
sqlanalyzer/src/main/resources/META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports
```

which activates four configuration classes:

| Class | Condition | Creates |
|---|---|---|
| `SqlAnalyzerMetricsConfiguration` | Micrometer on classpath | `AnalyzerMetrics` (Micrometer-backed if a `MeterRegistry` bean exists, otherwise no-op) |
| `SqlAnalyzerOpenTelemetryConfiguration` | `opentelemetry-api` on classpath, `sqlanalyzer.otel.enabled=true` (default) | `OpenTelemetryTraceContextCapture` and `OpenTelemetryReportSink` (see [OpenTelemetry / SigNoz](#opentelemetry--signoz)) |
| `SqlAnalyzerAutoConfiguration` | `sqlanalyzer.enabled=true` (default) | The whole pipeline: `SqlNormalizer`, `EventQueue`, a no-op `TraceContextCapture` fallback, `EventCollector`, `QueryEventListener`, `Aggregator`, the 7 detectors, `ReportStore`, `RecommendationEngine` (fed every `ReportSink` bean), `DetectionEngine`, `Correlator`, `AnalysisDispatcher`, and the `DataSourceProxyBeanPostProcessor` |
| `SqlAnalyzerWebAutoConfiguration` | Servlet web app | `RequestCorrelationFilter` (highest precedence) and, only with `sqlanalyzer.report.endpoint-enabled=true`, `ReportController` |

Two wiring details matter most:

**1. The DataSource hijack.** `DataSourceProxyBeanPostProcessor` is registered as a `static @Bean`
(static so it participates very early in the bean lifecycle). As Spring creates every *other* bean,
this processor inspects each one; when it sees a `DataSource` (e.g. your `HikariDataSource`), it
returns a `datasource-proxy` wrapper instead of the original. Hibernate/JPA/JOOQ/raw JDBC all ask
Spring for "the DataSource" and unknowingly receive the proxy. This is *why* integration needs zero
code. The listener is resolved lazily (through a `Supplier`) so that registering the processor does
not force the analyzer beans to initialize prematurely.

**2. The background engine boot.** `AnalysisDispatcher implements SmartLifecycle`. When the context
is fully ready, Spring calls its `start()`, which launches the virtual-thread workers and a periodic
aggregate scheduler. You can see this at startup: `AnalysisDispatcher started [workers=2]`.

---

## Phase 2: Runtime flow (what happens per request)

A single HTTP request crosses two threading worlds — the **hot path** (request thread) and the
**cold path** (virtual threads):

1. **Correlation starts.** `RequestCorrelationFilter.doFilterInternal` runs first (registered at
   `HIGHEST_PRECEDENCE`). It generates a `requestId` (UUID) and stores it in `RequestContext` — a
   `ThreadLocal` — and in the SLF4J MDC for logging.
2. **Your code runs normally.** Controller → `@Transactional` service → repository → Hibernate →
   JDBC → the **wrapped** `ProxyDataSource`.
3. **Interception fires.** For each statement, `datasource-proxy` calls
   `QueryEventListener.afterQuery(...)` **on the request thread**. The listener extracts duration
   (ms → ns), row count (from the JDBC result / update count), and a transaction id (the JDBC
   connection id), then calls the collector for every query in the batch. If the analyzer fails
   here, the listener logs it (never the SQL) and swallows it, so the application's query is not affected.
4. **Lightweight capture.** `EventCollector.collect(...)` does the only "thinking" on the hot path,
   and it is deliberately cheap: normalize the SQL (`SqlNormalizer`: literals → `?`, IN-lists
   collapsed, whitespace squashed, lowercased), hash it (SHA-256, truncated), detect the query type,
   read the `requestId` from the `ThreadLocal`, optionally capture a stack hint, read the active
   trace context if OpenTelemetry is present (another `ThreadLocal` read), and assemble an
   immutable `QueryEvent` record.
5. **Handoff and bail.** The event is `offer`ed onto `EventQueue`. The request thread's involvement
   ends here — this is the hot/cold boundary.
6. **Request-end marker.** When the response completes, the filter's `finally` block calls
   `eventQueue.offerRequestEnd(requestId)` and clears the `ThreadLocal`/MDC. That marker is how the
   cold side learns a request's query window is complete.
7. **Cold path drains.** `AnalysisDispatcher`'s virtual-thread workers loop on `eventQueue.poll(...)`.
   - A `Query` item → `Correlator.onEvent()` (bucket by requestId) **and** `Aggregator.record()`
     (per-hash sliding-window latency samples).
   - A `RequestEnd` item → `Correlator.onRequestEnd()` removes that request's list and hands the
     **full ordered sequence** to the `DetectionEngine`.
8. **Detection runs.** `DetectionEngine.analyzeRequest()` runs every request-scoped detector. A
   separate scheduled pass (every 30s) runs `analyzeAggregate()` for the `LongRunningQueryDetector`
   and discards requests that have been idle in the `Correlator` for 5 minutes.
9. **Recommendation + storage.** Each `Detection` goes to `RecommendationEngine.handle()`: count it
   in the metric → dedup (the same finding is reported at most once per 60s) → map `DetectionType` to
   advice → build a `Recommendation` → write to `ReportStore` and every `ReportSink` bean.
   Request-scoped recommendations carry the request's trace context.
10. **Read-out.** If `sqlanalyzer.report.endpoint-enabled=true`, `ReportController` exposes the store at
    `/api/v1/sqlanalyzer/reports` and `/summary`.

---

## Architecture diagram

```mermaid
flowchart TD
    subgraph hot [HOT PATH - request thread]
        Filter["RequestCorrelationFilter<br/>assigns requestId -> ThreadLocal"]
        DS["ProxyDataSource<br/>(wraps real DataSource)"]
        Listener["QueryEventListener.afterQuery()"]
        Collector["EventCollector<br/>normalize + hash + build QueryEvent"]
    end
    subgraph cold [COLD PATH - virtual threads]
        Queue[("EventQueue<br/>bounded ArrayBlockingQueue (FIFO)")]
        Dispatcher["AnalysisDispatcher<br/>N virtual-thread workers"]
        Correlator["Correlator<br/>group by requestId"]
        Aggregator["Aggregator<br/>per-hash sliding window"]
        Engine["DetectionEngine<br/>7 detectors"]
        Reco["RecommendationEngine<br/>dedup + advice"]
        Store["ReportStore<br/>in-memory ring buffer"]
        Sink["ReportSink beans<br/>(pluggable, fan-out; OTel span sink)"]
        Metrics["AnalyzerMetrics<br/>(optional Micrometer)"]
    end
    Filter --> DS --> Listener --> Collector --> Queue
    Queue --> Dispatcher
    Dispatcher --> Correlator
    Dispatcher --> Aggregator
    Correlator --> Engine
    Aggregator --> Engine
    Engine --> Reco
    Reco --> Store
    Reco --> Sink
    Reco --> Metrics
```

---

## Most important classes

If you internalize these, you understand the library:

1. **`DataSourceProxyBeanPostProcessor`** — the magic; wraps the `DataSource`. Without it, nothing is observed.
2. **`QueryEventListener`** — the interception callback; the bridge from `datasource-proxy` into the library.
3. **`EventCollector` + `SqlNormalizer`** — hot-path capture, plus the normalization/hashing that makes "the same query shape" groupable.
4. **`EventQueue`** — the hot/cold boundary and safety valve (drop-newest backpressure).
5. **`AnalysisDispatcher`** — the cold-path engine; owns the virtual threads and the periodic aggregate pass.
6. **`Correlator`** — groups events by `requestId`; this is what makes N+1 detectable at all.
7. **`Detector` implementations** (`analyzer/detection/impl/`) — the actual rules; small, independent, threshold-driven.
8. **`RecommendationEngine` + `ReportStore`** — turn raw detections into deduplicated, retrievable advice.
9. **`SqlAnalyzerAutoConfiguration`** — wiring that assembles all of the above.

---

## FAQ / deep dive

### What happens to the event queue?

`EventQueue` wraps a single **bounded `java.util.concurrent.ArrayBlockingQueue<QueueItem>`** held in
JVM heap. The request thread is the **producer** (`offerEvent` / `offerRequestEnd`); the
`AnalysisDispatcher` workers are the **consumers** (`poll`). Items are one of two kinds (a sealed
`QueueItem`): `QueueItem.Query` (a captured `QueryEvent`) or `QueueItem.RequestEnd` (a marker that a
request finished). Once a worker polls an item, it is removed from the queue and routed to the
correlator/aggregator. The queue itself stores nothing permanently — it is a transient handoff buffer.

### Are the analytics exported somewhere or persisted in a database?

**Not by default.** Out of the box there is **no database persistence**. Detections and
recommendations live only in the in-memory `ReportStore`. There are, however, four optional
export/observation channels:

1. **`ReportSink`** — a pluggable interface called for every recommendation. Every `ReportSink`
   bean is called (fan-out); with none, nothing is exported. This is the extension point for real
   persistence (see next question).
2. **`AnalyzerMetrics`** — if Micrometer is present, detection counters (tagged by type and
   severity), a queue depth gauge and a dropped events counter are published, so they can be scraped
   by Prometheus or pushed over OTLP.
3. **OpenTelemetry spans** — if `opentelemetry-api` is present, each recommendation is also
   exported as a span inside the offending request's trace (see
   [OpenTelemetry / SigNoz](#opentelemetry--signoz)).
4. **`ReportController`** — read-only HTTP endpoints (`/api/v1/sqlanalyzer/reports`, `/summary`)
   for ad-hoc inspection. Off by default, see [Use it in your application](#use-it-in-your-application).

### How do reports and recommendations get stored, and where?

The default store is `ReportStore`: a **bounded in-memory ring buffer** (`ArrayDeque`, default
capacity 500, configurable via `sqlanalyzer.report.capacity`) plus per-type counts. When it exceeds
capacity, the oldest recommendation is dropped. It is **process-local and volatile** — restarting the
app clears it.

`RecommendationEngine.handle()` is the single write point. For each detection it:
- counts the detection in the metric, duplicate or not,
- suppresses repeats of a finding for 60 seconds after it was reported. Repeats do not extend the
  window, so a constant problem is reported again about once a minute,
- maps the `DetectionType` to human advice (description + suggested fix),
- writes the resulting `Recommendation` to `ReportStore` and to every `ReportSink`.
  A sink that throws is logged and skipped; it does not stop the other sinks.

### In a real system there must be some storage — how would I add it?

Yes. For anything beyond local debugging you provide your own `ReportSink` bean and the library uses
it automatically. `RecommendationEngine` calls every `ReportSink` bean, so yours runs alongside the
OpenTelemetry sink rather than replacing it. Sinks run on the analysis workers, never on the request
thread. Example: persist to a table.

```java
@Component
class JdbcReportSink implements ReportSink {

    private final JdbcTemplate jdbc;

    JdbcReportSink(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void export(Recommendation r) {
        jdbc.update(
            "INSERT INTO sql_recommendation (type, severity, request_id, description, action, created_at) " +
            "VALUES (?, ?, ?, ?, ?, ?)",
            r.type().name(), r.severity().name(), r.requestId(),
            r.description(), r.suggestedAction(), Timestamp.from(r.createdAt()));
    }
}
```

Other realistic sinks: append JSON lines for a CI/CD gate (fail the build on a HIGH-severity
detection), publish to Kafka, or push to a log aggregator. The point of the `ReportSink` seam is that
the **library stays storage-agnostic** — it never forces JPA or a DB on a consumer.

### One HTTP request triggers multiple SQL executions — how do I know two SQLs belong to the same request / transaction?

Two independent correlation keys are attached to **every** `QueryEvent`:

- **`requestId`** — the HTTP correlation. `RequestCorrelationFilter` mints a UUID per request and
  stores it in a `ThreadLocal` (`RequestContext`). Because JDBC executes on the same request thread,
  `EventCollector` reads that `ThreadLocal` and stamps it onto each event. **Crucially, the id is
  *copied into the event* before the event crosses into the queue** — `ThreadLocal`s do not follow
  data onto worker threads, so copying is mandatory. On the cold side, `Correlator` buckets events
  into a `ConcurrentHashMap<requestId, List<QueryEvent>>`. When the matching `RequestEnd` marker
  arrives, that list *is* "all SQLs for that one request," in order. That is exactly what the N+1
  and repeated-query detectors consume.

- **`transactionId`** — the database-connection correlation. It is derived from the
  `datasource-proxy` **connection id** (`execInfo.getConnectionId()`). Statements sharing a
  connection (and thus, within a `@Transactional` boundary, a transaction) share this id. The
  `TransactionSpanAnomalyDetector` groups by it to spot oversized transactions.

  > Honest caveat: this is a **connection** identifier, not a true database transaction id. Within a
  > standard request-scoped transaction the two line up, but with connection pooling reuse or manual
  > connection juggling it is an approximation. See *Known limitations*.

### What is the component that checks the queue?

`AnalysisDispatcher`. On `start()` it submits `workerCount` (default 2, see
`sqlanalyzer.queue.workers`) identical `drainLoop()` tasks to a virtual-thread executor. Each loop
calls `eventQueue.poll(200ms, MILLISECONDS)` and, for any item returned, calls `dispatch(...)` which
fans `Query` items into the `Correlator` + `Aggregator` and routes `RequestEnd` items to
`Correlator.onRequestEnd()`. A separate single daemon thread runs the periodic aggregate detection
pass and the eviction of abandoned requests every 30 seconds. Exceptions in a worker are caught and
logged so one bad item never kills the loop.

### What happens when the queue is full?

It applies a **drop-newest** policy. `EventQueue.offerEvent`/`offerRequestEnd` use the non-blocking
`ArrayBlockingQueue.offer(...)`; if the queue is at capacity, `offer` returns `false`, the event is
**discarded**, and an `AtomicLong droppedCount` is incremented (exposed as a Micrometer counter,
`sqlanalyzer.queue.dropped`). The request thread is **never blocked** — under load the analyzer
sacrifices completeness to protect application latency. This is the concrete implementation of
"graceful degradation" / "overhead must not correlate with the critical path."

What a drop costs:
- **A dropped query** leaves its request under-counted. A detector with a high threshold misses
  first: in the load test below, TRANSACTION_SPAN_ANOMALY (50 statements) fell far more than
  BULK_INSTEAD_OF_BATCH (10).
- **A dropped end marker** leaves the request's window in `Correlator`. It is never analyzed, and
  it is evicted after 5 minutes idle (counted in `sqlanalyzer.requests.evicted`).

With the defaults the queue almost never fills: the workers only do map and deque inserts per
event, which is much faster than the database can produce events. See [Load testing](#load-testing).

### Is this a priority queue? Is it in memory only?

No, it is **not** a priority queue — it is a plain **FIFO `ArrayBlockingQueue`**; all events are
equal and processed in arrival order. And yes, it is **in-memory only** (JVM heap, single process).
There is no disk spillover, no broker, no cross-process durability. If the process dies, in-flight
events and the in-memory reports are gone. (Durable, cross-instance analysis is explicitly out of
scope per the research method — this is a single-instance, application-side tool.)

### Where do the virtual threads come from? Where do they live?

They are **Java 21 virtual threads**, created in `AnalysisDispatcher.start()` via
`Executors.newVirtualThreadPerTaskExecutor()`. They live **inside the application's JVM process**,
managed by that executor; the dispatcher holds the only reference. Virtual threads are **not** OS
threads — the JVM multiplexes (mounts/unmounts) many of them onto a small pool of carrier *platform*
threads (the default `ForkJoinPool`). When a worker blocks in `poll(...)` waiting for events, its
virtual thread is cheaply unmounted, so idle workers cost almost nothing. They are shut down in
`AnalysisDispatcher.stop()` (a `SmartLifecycle` callback) when the Spring context closes. The
periodic aggregate scheduler uses one separate **daemon platform thread** named `sqlanalyzer-aggregate`.

---

## Configuration reference

All properties are optional and have sensible defaults. Prefix: `sqlanalyzer`.

| Property | Default | Meaning |
|---|---|---|
| `sqlanalyzer.enabled` | `true` | Master switch for the whole library |
| `sqlanalyzer.capture-raw-sql` | `true` | Keep the raw (un-normalized) SQL on each event (high cardinality) |
| `sqlanalyzer.capture-stack-hint` | `false` | Capture a short stack hint to locate the originating app class |
| `sqlanalyzer.queue.capacity` | `10000` | Max buffered events before drop-newest kicks in |
| `sqlanalyzer.queue.workers` | `2` | Number of virtual-thread analysis workers |
| `sqlanalyzer.detectors.n-plus-one-threshold` | `3` | Identical PK lookups within one request to flag N+1 |
| `sqlanalyzer.detectors.repeated-query-threshold` | `2` | Identical query repeats within one request |
| `sqlanalyzer.detectors.missing-pagination-row-count` | `1000` | Returned rows for an unbounded SELECT |
| `sqlanalyzer.detectors.long-running-millis` | `500` | p95 latency threshold (ms) |
| `sqlanalyzer.detectors.bulk-threshold` | `10` | Identical INSERT/UPDATE within one request |
| `sqlanalyzer.detectors.transaction-span-threshold` | `50` | Statements within one transaction |
| `sqlanalyzer.report.capacity` | `500` | Max recommendations kept in the in-memory store |
| `sqlanalyzer.report.endpoint-enabled` | `false` | Expose the read-only report controller (web apps only). It has no login: protect it before enabling |
| `sqlanalyzer.otel.enabled` | `true` | Capture trace context and export recommendations as OpenTelemetry spans (only with `opentelemetry-api` on the classpath) |

Thresholds are per-application because, as the method notes, *what is an anomaly in one service may
be normal in another*.

---

## Running the demo

The demo (a catalog/orders app deliberately seeded with anti-patterns) is the separate module
`sqlanalyzer-demo`. It depends on the library jar like any other consumer, and it is **not** shipped
with the library. `bootTestRun` boots a throwaway PostgreSQL via Testcontainers, so Docker /
Colima must be running.

```bash
cd sqlanalyzer
./gradlew bootTestRun        # starts on http://localhost:8080
```

> `bootTestRun` starts `TestSqlanalyzerApplication`: `DemoApplication` plus a Testcontainers PostgreSQL.
> `./gradlew bootRun` starts `DemoApplication` alone, without Docker, on your own PostgreSQL: set
> `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME` and `SPRING_DATASOURCE_PASSWORD`. Use a database
> only for the demo, because it drops and recreates its tables (`ddl-auto=create-drop`).

In a second terminal, trigger the anti-patterns and read the findings:

```bash
# generate inefficient access patterns
curl localhost:8080/api/demo/orders
curl localhost:8080/api/demo/products
curl localhost:8080/api/demo/products/raw
curl localhost:8080/api/demo/orders/1/repeated
curl -X POST "localhost:8080/api/demo/import?count=60"

# read what the analyzer detected + its recommendations (wait ~1s; analysis is async)
curl localhost:8080/api/v1/sqlanalyzer/reports
curl localhost:8080/api/v1/sqlanalyzer/summary

# optional: Micrometer metrics
curl localhost:8080/actuator/prometheus | grep sqlanalyzer
```

To generate continuous traffic instead, run `demoTraffic` while the demo is up:

```bash
./gradlew demoTraffic                       # 300 s at about 10 requests/s
./gradlew demoTraffic -Pseconds=60 -Prps=20 # optional: -PbaseUrl=http://localhost:8080
```

The rate rises and falls in a wave. 64% of the requests go to the healthy endpoint
`GET /api/demo/orders/{id}`, the rest to the anti-patterns above. 6% are
`POST /import?count=60&rollback=true`, which runs its 60 INSERTs and then rolls back, so the
products table does not grow however long the tool runs. At the end it prints requests, errors and
latency per endpoint, and what the analyzer did meanwhile (from `/actuator/metrics`). For load
scenarios, see [Load testing](#load-testing).

Detection is asynchronous and request-scoped detectors fire only when a request **finishes**, so
allow a moment after the calls before reading `/reports`.

### Load testing

`demoTraffic` has load scenarios, chosen with `-Pscenario`:

| Scenario | What it does | Defaults |
|---|---|---|
| `mix` | the wave above, at `-Prps` | 300 s, 10 req/s |
| `burst` | `-Pconcurrency` clients, each sending its next request as soon as the last is answered | 60 s, 100 clients |
| `spike` | `burst` for 10 s, then 20 s idle, repeated | 120 s, 100 clients |
| `flood` | clients on `GET /api/demo/flood?queries=N`, which runs N lookups in one request | 60 s, 100 clients, 2000 queries |
| `slow` | `mix` plus 10% `GET /api/demo/slow?ms=600` (a `pg_sleep` query) | 300 s, 10 req/s |

```bash
./gradlew demoTraffic -Pscenario=burst -Pconcurrency=200 -Pseconds=60
./gradlew demoTraffic -Pscenario=flood -Pconcurrency=50 -Pqueries=2000
```

With the default settings the analyzer is not the bottleneck. On a laptop with the
Testcontainers PostgreSQL:

| Run | Result |
|---|---|
| `burst`, 200 clients, 60 s | 1,186 req/s, 430,024 events, 0 dropped, every request that reached the app analyzed |
| `flood`, 50 clients, 2000 queries | about 17,700 events/s, 0 dropped |

The 10-connection pool is the limit there, not the two workers. `slow` shows the database side:
LONG_RUNNING_QUERY appears within 30 s. At `-Prps=150` the sleeping queries hold the whole pool, and
the p95 of the healthy endpoint rises from about 4 ms to about 450 ms: the database got slow, not the
analyzer.

To see what overload costs, add the `stress` profile
(`sqlanalyzer-demo/src/main/resources/application-stress.properties`). It shrinks the queue to 2,000, uses one worker,
and adds a demo-only detector (`StressAnalysisDelay`) that sleeps 5 ms per analyzed request, so the
workers become slower than the demo:

```bash
SPRING_PROFILES_ACTIVE=signoz,stress ./gradlew bootTestRun
# PowerShell: $env:SPRING_PROFILES_ACTIVE='signoz,stress'; .\gradlew.bat bootTestRun
./gradlew demoTraffic -Pscenario=burst -Pconcurrency=100 -Pseconds=60
```

| Run (`stress`) | Result |
|---|---|
| `burst`, 100 clients, 60 s | 1,221 req/s, 461,685 events dropped, 3,963 of 73,370 requests analyzed, average queue wait 2.5 s, 0 HTTP errors |
| `spike`, 100 clients, 90 s | 221,756 dropped, average queue wait 2.4 s |

The request rate is the same as without `stress`: the requests did not get slower, the analysis
just became incomplete. About 5 minutes later `sqlanalyzer.requests.evicted` rises for the requests
whose end marker was dropped. The "SQL Analyzer" dashboard shows all of this: dropped events,
analysis lag, events processed, requests analyzed vs evicted, and JVM heap.

Two things to keep in mind when reading the numbers:
- Under heavy load, memory goes to `Aggregator` (every sample for 60 to 90 s) and to open request
  windows in `Correlator`, not to the queue, which is bounded.
- Client errors under very high concurrency (for example `IOException`) come from the client
  machine's connections; the tool prints their kind. They are not analyzer errors.

To verify the library build and run the test suite:

```bash
./gradlew build               # both modules: jars + unit + integration tests (needs Docker)
./gradlew :sqlanalyzer:build  # only the library jar and its unit tests (no Docker)
```

---

## OpenTelemetry / SigNoz

The analyzer can export its findings over OpenTelemetry, so they land in SigNoz, Grafana, Jaeger,
Datadog or any OTLP backend. OTel is only the transport: the classification ("this is N+1, use
JOIN FETCH") still comes from the analyzer. The library depends on `opentelemetry-api` only as
`compileOnly`; nothing changes for consumers that don't have it.

### What is exported

**Metric** (via Micrometer, any registry, e.g. `micrometer-registry-otlp`):

| Name | Type | Tags |
|---|---|---|
| `sqlanalyzer.detections` | counter | `type` (e.g. `n_plus_one`), `severity` (`high`/`medium`/`low`) |
| `sqlanalyzer.queue.size` | gauge | — |
| `sqlanalyzer.queue.dropped` | counter | — |
| `sqlanalyzer.analysis.lag` | timer (histogram) | — |
| `sqlanalyzer.requests.analyzed` | counter | — |
| `sqlanalyzer.requests.evicted` | counter | — |

`sqlanalyzer.analysis.lag` is the time from capturing a query on the request thread to a worker
processing it: the queue wait. Its count is the number of events processed. `requests.analyzed`
counts request windows handed to the detectors; `requests.evicted` counts windows discarded
unanalyzed after 5 minutes idle. All three are recorded on the workers, never on the request thread.
`queue.size` is read only at each export (10 s in the demo), so a short spike can fall between two
reads; the lag shows it reliably.

Every detection is counted: sampled or not, and also when its recommendation is suppressed as a
duplicate. A slow query counts once per 30s aggregate pass, not once per execution. Tags are
low-cardinality by design: SQL text and `requestId` go on spans, never on metrics.

**Span** `sqlanalyzer.recommendation` (scope `com.sofiauni.sqlanalyzer`, kind `INTERNAL`), one per
recommendation:

| Attribute | Example |
|---|---|
| `sqlanalyzer.type` | `N_PLUS_ONE` |
| `sqlanalyzer.severity` | `HIGH` |
| `sqlanalyzer.request_id` | analyzer request UUID (absent for aggregate detections) |
| `sqlanalyzer.description` | `N+1 query pattern: …` |
| `sqlanalyzer.suggested_action` | `Use JOIN FETCH, …` |
| `sqlanalyzer.sample_sql` | string array of normalized SQL |

The span is a **child of the request's server span**, so it shows up in that request's trace
waterfall. Because analysis runs after the request has finished, the trace context is captured on
the request thread with each query (a `ThreadLocal` read, like `requestId`) and carried to the
worker. The `/api/v1/sqlanalyzer/reports` JSON (if the endpoint is enabled) includes the same `trace`
(traceId, spanId), so a report entry can be looked up in the tracing UI.

Caveats:
- If the request's trace was **not sampled**, no recommendation span is exported (parent-based
  sampling). The metric still counts it.
- `LONG_RUNNING_QUERY` is an aggregate detection with no single request, so it becomes a **root span**.
- The span starts after the request span ended, so it trails the server span in the waterfall.
- Export is best-effort. If the collector is down or the SDK's span queue is full, recommendation
  spans are lost and no analyzer metric shows it; failed exports appear only in the application's log.
  Metrics are cumulative by default, so counts catch up on the next successful push unless the
  application restarts first. `/api/v1/sqlanalyzer/reports`, if enabled, still lists recent findings.

### Enabling it in an application

The library uses the application's `OpenTelemetry` bean. With Spring Boot that means
`spring-boot-starter-actuator` plus:

```gradle
implementation 'io.micrometer:micrometer-tracing-bridge-otel'   // traces + OpenTelemetry bean
implementation 'io.opentelemetry:opentelemetry-exporter-otlp'   // span export
implementation 'io.micrometer:micrometer-registry-otlp'         // metric export
```

```properties
management.tracing.sampling.probability=1.0
management.otlp.tracing.endpoint=http://localhost:4318/v1/traces
management.otlp.metrics.export.url=http://localhost:4318/v1/metrics
```

With the OpenTelemetry Java agent instead, no bean is needed: the library falls back to
`GlobalOpenTelemetry`. Turn the whole feature off with `sqlanalyzer.otel.enabled=false`.

### Local SigNoz quick start

SigNoz Community edition is free to self-host. On Windows run it with Docker Engine inside WSL2,
not Docker Desktop (ClickHouse Keeper can crash under Docker Desktop). Install it with the
`foundryctl` installer from the SigNoz docs. In this setup the UI is moved to **:3301**, because the
demo app uses 8080. OTLP listens on :4317 (gRPC) and :4318 (HTTP).

Run the demo with the `signoz` profile (`sqlanalyzer-demo/src/main/resources/application-signoz.properties`), which
samples every request and exports traces and metrics (10s step) to `localhost:4318`:

```bash
SPRING_PROFILES_ACTIVE=signoz ./gradlew bootTestRun
# PowerShell: $env:SPRING_PROFILES_ACTIVE='signoz'; .\gradlew.bat bootTestRun

curl localhost:8080/api/demo/orders        # N+1
curl localhost:8080/api/demo/products/raw  # SELECT *
```

Then in SigNoz (http://localhost:3301), service `sqlanalyzer-demo`:
- **Traces:** filter `name = 'sqlanalyzer.recommendation'` or `sqlanalyzer.type = 'N_PLUS_ONE'`
  and open the trace to see the advice under `GET /api/demo/orders`.
- **Metrics:** chart `sqlanalyzer.detections` grouped by `type` and `severity`.

Identical findings are de-duplicated for 60s, so repeat calls within a minute add no new span. The
metric still counts them.

For charts, import the ready-made dashboard `docs/signoz/sqlanalyzer-dashboard.json` (in SigNoz:
Dashboards → New dashboard → Import JSON) and run `./gradlew demoTraffic`. Use the load scenarios
in [Load testing](#load-testing) to fill the analyzer panels (lag, drops, evictions, heap).

Without the profile, OTLP metric export is off (`management.otlp.metrics.export.enabled=false` in
the demo's `application.properties`) and no trace exporter is configured, so tests and CI never call out.

### Querying with the SigNoz MCP server

The official SigNoz MCP server lets an AI assistant query the same data (`signoz_list_services`,
`signoz_search_traces`, `signoz_query_metrics`, …). Run it in HTTP mode (e.g. the
`signoz/signoz-mcp-server` image with `TRANSPORT_MODE=http`, `SIGNOZ_URL`, and `SIGNOZ_API_KEY` from
a SigNoz service account with the Admin role), then register it:

```bash
claude mcp add --scope user --transport http signoz http://localhost:8000/mcp
```

---

## Known limitations

These follow the research method's stated scope (section 4.7), plus a couple of implementation notes:

- **In-memory, single-instance, volatile.** No persistence and no cross-service/cross-instance
  correlation by default. Add a `ReportSink` for durability, or export to an OpenTelemetry backend.
- **`transactionId` is a connection id**, not a true DB transaction id — an approximation under
  connection-pool reuse.
- **Row count is best-effort.** `datasource-proxy` exposes affected-row counts for writes but not
  consumed rows for `SELECT`s, so `MissingPaginationDetector` mostly fires on structural unbounded
  scans (no `WHERE`/`LIMIT`) rather than a strict `rowCount >= N`.
- **Abandoned requests are never analyzed.** A request's end marker can be dropped by a full queue, or
  handled by another worker before the request's last query. What is left in the `Correlator` is
  discarded after 5 minutes without a new query. For the same reason, a request that runs no SQL for
  over 5 minutes loses its earlier queries from the analysis.
- **Textual (not AST) normalization.** Two semantically equal queries with different text may hash
  differently. An AST-based normalizer would be more precise but heavier.
- **PostgreSQL is the primary target.** Other dialects need normalization/pagination rules checked
  (e.g. `TOP` in SQL Server).
```
