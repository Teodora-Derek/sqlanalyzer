package com.sofiauni.sqlanalyzer.config;

import com.sofiauni.sqlanalyzer.analyzer.metrics.AnalyzerMetrics;
import com.sofiauni.sqlanalyzer.analyzer.metrics.MicrometerAnalyzerMetrics;
import com.sofiauni.sqlanalyzer.analyzer.metrics.NoOpAnalyzerMetrics;
import com.sofiauni.sqlanalyzer.analyzer.pipeline.AnalysisDispatcher;
import com.sofiauni.sqlanalyzer.analyzer.telemetry.OpenTelemetryReportSink;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import net.ttddyy.dsproxy.support.ProxyDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** The library as different consumers see it: with and without the optional dependencies. */
class SqlAnalyzerAutoConfigurationTest {

    private final ApplicationContextRunner consumer = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    SqlAnalyzerMetricsConfiguration.class,
                    SqlAnalyzerOpenTelemetryConfiguration.class,
                    SqlAnalyzerAutoConfiguration.class,
                    SqlAnalyzerWebAutoConfiguration.class))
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
}
