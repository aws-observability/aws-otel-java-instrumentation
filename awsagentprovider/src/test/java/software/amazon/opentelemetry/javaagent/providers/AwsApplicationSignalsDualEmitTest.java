/*
 * Copyright Amazon.com, Inc. or its affiliates.
 *
 * Licensed under the Apache License, Version 2.0 (the "License").
 * You may not use this file except in compliance with the License.
 * A copy of the License is located at
 *
 *  http://aws.amazon.com/apache2.0
 *
 * or in the "license" file accompanying this file. This file is distributed
 * on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either
 * express or implied. See the License for the specific language governing
 * permissions and limitations under the License.
 */

package software.amazon.opentelemetry.javaagent.providers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static software.amazon.opentelemetry.javaagent.providers.AwsApplicationSignalsCustomizerProvider.APPLICATION_SIGNALS_ENABLED_CONFIG;
import static software.amazon.opentelemetry.javaagent.providers.AwsApplicationSignalsCustomizerProvider.OTEL_METRICS_EXPORTER;

import io.opentelemetry.contrib.awsxray.AwsXrayRemoteSampler;
import io.opentelemetry.sdk.autoconfigure.spi.ConfigProperties;
import io.opentelemetry.sdk.autoconfigure.spi.internal.DefaultConfigProperties;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.SdkMeterProviderBuilder;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * Application Signals running next to the CloudWatch plugin for OpenTelemetry loaded as a javaagent
 * extension ("dual emit": Application Signals metrics plus the plugin's OTLP span metrics).
 */
class AwsApplicationSignalsDualEmitTest {

  private static final String PLUGIN_SCOPE = "cloudwatch.plugin.otel.span_metrics";
  private static final String JMX_SCOPE = "io.opentelemetry.jmx";

  private final AwsApplicationSignalsCustomizerProvider provider =
      new AwsApplicationSignalsCustomizerProvider();

  @Test
  void wrapsXraySamplerAndKeepsItForAdaptiveSampling() {
    AwsXrayRemoteSampler xray = mock(AwsXrayRemoteSampler.class);

    Sampler result = provider.customizeSampler(xray, appSignalsConfig(Collections.emptyMap()));

    assertThat(result).isInstanceOf(AlwaysRecordSampler.class);
    // The captured X-Ray sampler is what receives the exporter for adaptive sampling.
    SpanExporter exporter = mock(SpanExporter.class);
    provider.customizeSpanExporter(exporter, appSignalsConfig(Collections.emptyMap()));
    verify(xray).setSpanExporter(org.mockito.ArgumentMatchers.any());
  }

  @Test
  void doesNotRewrapItsOwnRecordForcingSampler() {
    Sampler wrapped = AlwaysRecordSampler.create(Sampler.alwaysOff());

    assertThat(provider.customizeSampler(wrapped, appSignalsConfig(Collections.emptyMap())))
        .isSameAs(wrapped);
  }

  @Test
  void doesNotRewrapTheCloudWatchPluginSampler() {
    Sampler plugin =
        software.amazon.opentelemetry.cloudwatch.spanmetrics.AlwaysRecordSampler.create(
            Sampler.alwaysOff());

    assertThat(provider.customizeSampler(plugin, appSignalsConfig(Collections.emptyMap())))
        .isSameAs(plugin);
  }

  @Test
  void otlpMetricsExporterDoesNotDropPluginSpanMetrics() {
    // Dual emit: OTEL_METRICS_EXPORTER=otlp. The global MeterProvider must not drop the plugin's
    // scope, while JMX runtime metrics still flow.
    Map<String, Long> exported = collectPerScope(appSignalsConfig(exporter("otlp")));

    assertThat(exported).containsEntry(PLUGIN_SCOPE, 1L).containsEntry(JMX_SCOPE, 1L);
  }

  @Test
  void defaultNoneMetricsExporterDropsEverythingButRuntimeMetrics() {
    // The Application Signals default (OTEL_METRICS_EXPORTER=none) keeps a reader on the global
    // MeterProvider but drops every non-JMX instrument. The CloudWatch plugin must therefore stay
    // inert under "none" (it checks otel.metrics.exporter), or it would mark spans as already
    // metered while its metrics are dropped here.
    Map<String, Long> exported = collectPerScope(appSignalsConfig(exporter("none")));

    assertThat(exported).doesNotContainKey(PLUGIN_SCOPE).containsEntry(JMX_SCOPE, 1L);
  }

  private static Map<String, Long> collectPerScope(ConfigProperties config) {
    InMemoryMetricReader reader = InMemoryMetricReader.create();
    SdkMeterProviderBuilder builder = SdkMeterProvider.builder().registerMetricReader(reader);
    SDKMeterProviderBuilder.configureMetricFilter(
        config,
        builder,
        Collections.singleton(JMX_SCOPE),
        Logger.getLogger(AwsApplicationSignalsDualEmitTest.class.getName()));
    try (SdkMeterProvider meterProvider = builder.build()) {
      meterProvider.get(PLUGIN_SCOPE).counterBuilder("traces.span.metrics.calls").build().add(1);
      meterProvider.get(JMX_SCOPE).counterBuilder("jvm.threads.count").build().add(1);
      Collection<MetricData> metrics = reader.collectAllMetrics();
      return metrics.stream()
          .collect(
              Collectors.groupingBy(
                  m -> m.getInstrumentationScopeInfo().getName(), Collectors.counting()));
    }
  }

  private static Map<String, String> exporter(String name) {
    return Collections.singletonMap(OTEL_METRICS_EXPORTER, name);
  }

  private static ConfigProperties appSignalsConfig(Map<String, String> extra) {
    Map<String, String> props = new HashMap<>(extra);
    props.put(APPLICATION_SIGNALS_ENABLED_CONFIG, "true");
    props.put("otel.traces.sampler", "xray");
    return DefaultConfigProperties.createFromMap(props);
  }
}
