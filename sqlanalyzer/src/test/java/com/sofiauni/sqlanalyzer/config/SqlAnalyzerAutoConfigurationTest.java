package com.sofiauni.sqlanalyzer.config;

import com.sofiauni.sqlanalyzer.analyzer.metrics.AnalyzerMetrics;
import com.sofiauni.sqlanalyzer.analyzer.metrics.MicrometerAnalyzerMetrics;
import com.sofiauni.sqlanalyzer.analyzer.metrics.NoOpAnalyzerMetrics;
import com.sofiauni.sqlanalyzer.analyzer.pipeline.AnalysisDispatcher;
import com.sofiauni.sqlanalyzer.analyzer.report.ReportController;
import com.sofiauni.sqlanalyzer.analyzer.report.ReportStore;
import com.sofiauni.sqlanalyzer.analyzer.telemetry.OpenTelemetryReportSink;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import net.ttddyy.dsproxy.support.ProxyDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** The library as different consumers see it: with and without the optional dependencies. */
class SqlAnalyzerAutoConfigurationTest {

    private static final AutoConfigurations LIBRARY = AutoConfigurations.of(
            SqlAnalyzerMetricsConfiguration.class,
            SqlAnalyzerOpenTelemetryConfiguration.class,
            SqlAnalyzerAutoConfiguration.class,
            SqlAnalyzerWebAutoConfiguration.class);

    private final ApplicationContextRunner consumer = new ApplicationContextRunner()
            .withConfiguration(LIBRARY)
            .withBean(DataSource.class, () -> mock(DataSource.class));

    private final WebApplicationContextRunner webConsumer = new WebApplicationContextRunner()
            .withConfiguration(LIBRARY)
            .withBean(DataSource.class, () -> mock(DataSource.class));

    @Test
    void wrapsTheDataSourceAndUsesTheOptionalDependencies() {
        consumer.withBean(MeterRegistry.class, SimpleMeterRegistry::new).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(DataSource.class)).isInstanceOf(ProxyDataSource.class);
            assertThat(context.getBean(AnalyzerMetrics.class)).isInstanceOf(MicrometerAnalyzerMetrics.class);
            assertThat(context).hasSingleBean(OpenTelemetryReportSink.class);
        });
    }

    @Test
    void worksWithoutMicrometerAndOpenTelemetry() {
        consumer.withClassLoader(new FilteredClassLoader("io.micrometer.core", "io.opentelemetry")).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(DataSource.class)).isInstanceOf(ProxyDataSource.class);
            assertThat(context.getBean(AnalyzerMetrics.class)).isInstanceOf(NoOpAnalyzerMetrics.class);
            assertThat(context).doesNotHaveBean(OpenTelemetryReportSink.class);
        });
    }

    @Test
    void leavesTheDataSourceAloneWhenDisabled() {
        consumer.withPropertyValues("sqlanalyzer.enabled=false").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(DataSource.class)).isNotInstanceOf(ProxyDataSource.class);
            assertThat(context).doesNotHaveBean(AnalysisDispatcher.class);
        });
    }

    @Test
    void doesNotExposeTheReportEndpointByDefault() {
        webConsumer.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(ReportController.class);
            // the analysis itself still runs
            assertThat(context).hasBean("requestCorrelationFilter");
            assertThat(context).hasSingleBean(ReportStore.class);
        });
    }

    @Test
    void exposesTheReportEndpointWhenEnabled() {
        webConsumer.withPropertyValues("sqlanalyzer.report.endpoint-enabled=true").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(ReportController.class);
        });
    }

    @Test
    void doesNotExposeTheReportEndpointWhenDisabled() {
        webConsumer.withPropertyValues("sqlanalyzer.report.endpoint-enabled=false").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(ReportController.class);
        });
    }
}
