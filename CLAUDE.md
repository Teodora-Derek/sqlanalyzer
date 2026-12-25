# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

SQL Analyzer: a Spring Boot 3.5 / Java 21 auto-configuration **library** that finds inefficient SQL
at runtime, with no business-code changes in the consuming app. Base package `com.sofiauni.sqlanalyzer`.
There is no `main` class in `src/main`. See `README.md` for design rationale, config table and FAQ.

## Commands

Use `gradlew.bat` instead of `./gradlew` outside a POSIX shell.

- `./gradlew build` — jar + all tests. `SqlanalyzerApplicationTests` needs Docker (Testcontainers PostgreSQL).
- `./gradlew test --tests "*DetectorsTest" --tests "*SqlNormalizerTest"` — unit tests, no Docker.
- Single test method: `./gradlew test --tests "*DetectorsTest.methodName"`.
- No lint/format task is configured; `build` is the only gate.
- `./gradlew bootTestRun` — demo app on :8080, needs Docker (`bootRun` and `bootJar` don't apply).
- `./gradlew demoTraffic -Pscenario=mix -Pseconds=300 -Prps=10` — traffic against a running demo.
  Scenarios: `mix`, `burst`, `spike`, `flood`, `slow` (also `-Pconcurrency`, `-Pqueries`).
  Add the `stress` profile to the demo to make the analyzer slower than the demo and reproduce drops.
- CI (`.github/workflows/gradle-ci.yml`) runs `./gradlew build` on JDK 21.

## Layout

- `src/main` — shipped library:
  - `analyzer/{interception,collector,pipeline,correlation,aggregation}` — capture and grouping
  - `analyzer/{detection,recommendation,report,metrics,model}` — analysis and output
  - `analyzer/telemetry` — OpenTelemetry: `TraceContextCapture` (hot path) and
    `OpenTelemetryReportSink` (span export)
  - `config/` — auto-configuration and `SqlAnalyzerProperties`
    - `SqlAnalyzerOpenTelemetryConfiguration` is gated by `@ConditionalOnClass(OpenTelemetry)`
      and `sqlanalyzer.otel.enabled`
- `src/test` — tests plus the `demo/` app seeded with anti-patterns. Never shipped.
- Auto-config classes are registered in
  `src/main/resources/META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`.

## Pipeline

- Hot path (request thread): `RequestCorrelationFilter` → proxied `DataSource` → `QueryEventListener`
  → `EventCollector` → `EventQueue`
- Cold path (virtual threads): `AnalysisDispatcher` → `Correlator` / `Aggregator` → `DetectionEngine`
  → `RecommendationEngine` (counts every detection, then 60s dedup) → `ReportStore`, every `ReportSink` bean (fan-out, each
  isolated), `AnalyzerMetrics`
- `EventCollector` captures the trace context with `requestId`. `DetectionEngine` passes the
  request's first one to the `Recommendation`, and the OTel sink emits a child span of that request.
- Output:
  - `/api/v1/sqlanalyzer/reports` and `/summary`
  - Micrometer metrics: `sqlanalyzer.detections{type,severity}`; analyzer load: `sqlanalyzer.queue.size`,
    `.queue.dropped`, `.analysis.lag` (queue wait), `.requests.analyzed`, `.requests.evicted`
  - `sqlanalyzer.recommendation` spans
  - custom `ReportSink` beans
- Demo profile `signoz` (`src/test/resources/application-signoz.properties`) exports OTLP to
  localhost:4318. By default the OTLP export is off.

## Invariants (do not break)

- Analysis must never slow the request. Hot path does cheap work only: no blocking, no I/O.
  `EventQueue` uses non-blocking `offer` and drops the newest item when full.
- `QueryEventListener.afterQuery` never throws and never logs SQL: datasource-proxy doesn't guard
  listeners, so an exception there would fail the consumer's query.
- `requestId` is copied into `QueryEvent` on the request thread; ThreadLocals don't reach workers.
- `DataSourceProxyBeanPostProcessor` stays a `static @Bean` and resolves the listener lazily (`Supplier`).
- Library stays storage-agnostic: no JPA/DB dependency in `api`/`implementation`. Web, servlet,
  Micrometer and `opentelemetry-api` stay `compileOnly`, guarded by `@Conditional*`.
- Keep `@ConditionalOnMissingBean` on infrastructure beans so consumers can override them.
- The whole library is gated by `sqlanalyzer.enabled` (default true) on `SqlAnalyzerAutoConfiguration`;
  new auto-config classes must respect it and be added to the `.imports` file.
- Fixed timings (30s aggregate interval and 5 min request eviction in `AnalysisDispatcher`, 60s dedup in `RecommendationEngine`,
  60s window in `SqlAnalyzerAutoConfiguration`) are constants, not properties.
- Detector thresholds come from `SqlAnalyzerProperties` (prefix `sqlanalyzer`), never literals,
  because what counts as an anomaly differs per service.

## Detectors (`analyzer/detection/impl/`)

| Detector | Fires when (defaults) | Severity |
|---|---|---|
| `NPlusOneDetector` | same `SELECT … WHERE col = ?` ≥3 times in a request | HIGH |
| `RepeatedQueryDetector` | same SELECT ≥2 times in a request, unless it counts as N+1 | MEDIUM |
| `BulkInsteadOfBatchDetector` | same INSERT/UPDATE ≥10 times in a request | MEDIUM |
| `TransactionSpanAnomalyDetector` | ≥50 statements on one connection | MEDIUM |
| `MissingPaginationDetector` | unbounded, non-aggregate SELECT returning ≥1000 rows | HIGH |
| | …or with unknown row count and no WHERE | MEDIUM |
| `SelectStarDetector` | `SELECT *` | LOW |
| `LongRunningQueryDetector` | p95 ≥500 ms per query hash over a sliding window | MEDIUM |

`LongRunningQueryDetector` is the only `AggregateDetector` (scheduled every 30s). The other six are
`RequestScopedDetector`s, run when the request ends. Structural checks are regexes on normalized SQL.

## Adding a detector

1. Implement `RequestScopedDetector` or `AggregateDetector`; shared regexes go in `SqlPatterns`.
2. Add a `DetectionType` and its advice in `RecommendationEngine.adviceFor`.
3. Add any threshold to `SqlAnalyzerProperties`.
4. Register the `@Bean` in `SqlAnalyzerAutoConfiguration` (no component scanning).
5. Add a test in `DetectorsTest`, optionally a demo endpoint.
6. Update the README (config table, detector counts).

## Conventions

- Records for data carriers; plain constructors, wired explicitly in `config/`.
- SQL normalization (`SqlNormalizer`) is textual, not AST-based.
- PostgreSQL is the primary dialect.

## Known limitations

- Results are in memory, single-instance, and lost on restart.
- `transactionId` is really the connection id.
- SELECT row counts are best-effort.
- A request whose end marker is dropped, or handled before its last query, is evicted from
  `Correlator` after 5 min idle and never analyzed.
