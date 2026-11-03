package dev.fincore.messaging;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;

import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import dev.fincore.infrastructure.concurrent.StripedTaskExecutor;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.autoconfigure.metrics.MetricsAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.metrics.export.prometheus.PrometheusMetricsExportAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** Production YAML must export histogram buckets suitable for aggregate P95/P99. */
class SettlementMetricsConfigurationTest {
    /** 配置中的GC直方图必须实际暴露bucket，否则Grafana的P99表达式只会缺数。 */
    @Test
    void configuredGcPauseExportsHistogramBuckets() {
        new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withConfiguration(AutoConfigurations.of(MetricsAutoConfiguration.class,
                PrometheusMetricsExportAutoConfiguration.class))
            .run(context -> {
                PrometheusMeterRegistry registry = context.getBean(PrometheusMeterRegistry.class);
                registry.timer("jvm.gc.pause", "action", "test", "cause", "synthetic")
                    .record(Duration.ofMillis(25));
                assertTrue(registry.scrape().contains("jvm_gc_pause_seconds_bucket{"));
            });
    }

    /** Prometheus客户端会处理保留后缀，必须按真实scrape核对Gauge名称。 */
    @Test
    void matchingGaugeExportsTheDocumentedPrometheusName() {
        new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withConfiguration(AutoConfigurations.of(MetricsAutoConfiguration.class,
                PrometheusMetricsExportAutoConfiguration.class))
            .run(context -> {
                PrometheusMeterRegistry registry = context.getBean(PrometheusMeterRegistry.class);
                StripedTaskExecutor executor = new StripedTaskExecutor(1, 4, registry);
                try {
                    String scrape = registry.scrape();
                    assertTrue(scrape.lines().anyMatch(line ->
                        line.startsWith("fincore_matching_queue_depth{") && line.endsWith(" 0.0")), scrape);
                    assertFalse(scrape.lines().anyMatch(line ->
                        line.startsWith("fincore_matching_queue_depth_total{")
                            || line.startsWith("fincore_matching_queue_depth_total ")));
                } finally {
                    executor.shutdown();
                }
            });
    }
    /** Use the actual application configuration and Prometheus registry, with no database or Kafka. */
    @Test
    void configuredConsumerAndStageTimersExportHistogramBuckets() {
        new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withConfiguration(AutoConfigurations.of(MetricsAutoConfiguration.class,
                PrometheusMetricsExportAutoConfiguration.class))
            .run(context -> {
                PrometheusMeterRegistry registry = context.getBean(PrometheusMeterRegistry.class);
                registry.timer("fincore.settlement.consumer.processing", "type", "spot", "outcome", "success")
                    .record(Duration.ofMillis(25));
                registry.timer("fincore.settlement.consumer.stage", "type", "spot", "outcome", "success",
                    "stage", "lease").record(Duration.ofMillis(5));

                String scrape = registry.scrape();
                assertTrue(scrape.contains("fincore_settlement_consumer_processing_seconds_bucket{"));
                assertTrue(scrape.contains("fincore_settlement_consumer_stage_seconds_bucket{"));
                assertTrue(scrape.contains("le=\"+Inf\""));
            });
    }
}
