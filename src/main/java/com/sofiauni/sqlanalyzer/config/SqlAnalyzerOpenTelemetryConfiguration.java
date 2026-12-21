package com.sofiauni.sqlanalyzer.config;

import com.sofiauni.sqlanalyzer.analyzer.telemetry.OpenTelemetryReportSink;
import com.sofiauni.sqlanalyzer.analyzer.telemetry.OpenTelemetryTraceContextCapture;
import com.sofiauni.sqlanalyzer.analyzer.telemetry.TraceContextCapture;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.OpenTelemetry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;

/**
 * Optional OpenTelemetry export. Active only when {@code opentelemetry-api} is on the classpath and
 * neither {@code sqlanalyzer.enabled} nor {@code sqlanalyzer.otel.enabled} is {@code false}.
 * <ul>
 *   <li>captures the active trace context with every query, so recommendations can link to the
 *       originating request's trace;</li>
 *   <li>exports every recommendation as a {@code sqlanalyzer.recommendation} span, alongside any
 *       other {@code ReportSink} beans.</li>
 * </ul>
 * Uses the application's {@link OpenTelemetry} bean (e.g. Spring Boot's, with
 * {@code micrometer-tracing-bridge-otel}); without one it falls back to {@link GlobalOpenTelemetry},
 * which the OpenTelemetry Java agent sets.
 */
@AutoConfiguration(before = SqlAnalyzerAutoConfiguration.class)
@ConditionalOnClass(OpenTelemetry.class)
@ConditionalOnProperty(prefix = "sqlanalyzer", name = {"enabled", "otel.enabled"}, matchIfMissing = true)
public class SqlAnalyzerOpenTelemetryConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public TraceContextCapture traceContextCapture() {
        return new OpenTelemetryTraceContextCapture();
    }

    @Bean
    @ConditionalOnMissingBean(OpenTelemetryReportSink.class)
    public OpenTelemetryReportSink openTelemetryReportSink(ObjectProvider<OpenTelemetry> openTelemetry) {
        return new OpenTelemetryReportSink(() -> openTelemetry.getIfAvailable(GlobalOpenTelemetry::get));
    }
}
