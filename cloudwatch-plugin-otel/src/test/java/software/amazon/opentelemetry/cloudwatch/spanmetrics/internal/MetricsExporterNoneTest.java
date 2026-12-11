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

package software.amazon.opentelemetry.cloudwatch.spanmetrics.internal;

import static org.assertj.core.api.Assertions.assertThat;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.autoconfigure.AutoConfiguredOpenTelemetrySdk;
import io.opentelemetry.sdk.metrics.Aggregation;
import io.opentelemetry.sdk.metrics.InstrumentSelector;
import io.opentelemetry.sdk.metrics.View;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@code otel.metrics.exporter=none} while the host still owns a reader on the global
 * MeterProvider. This is what the ADOT Java agent does with Application Signals enabled: it
 * defaults the exporter to {@code none}, registers a reader that exports only the JMX runtime
 * scope, and drops every other instrument with a {@code *} view. The meter is then a real SDK
 * meter, so without a config check the plugin would stamp the dedup marker on spans while its
 * metrics are dropped, and nobody would produce the span metrics.
 */
class MetricsExporterNoneTest {

  private static final AttributeKey<String> SCHEMA_ATTR =
      AttributeKey.stringKey("aws.otel.span.metrics.schema");

  private final InMemorySpanExporter spanExporter = InMemorySpanExporter.create();
  private OpenTelemetrySdk sdk;

  @BeforeEach
  void reset() {
    OpenTelemetryHolder.reset();
  }

  @AfterEach
  void tearDown() {
    if (sdk != null) {
      sdk.close();
    }
    OpenTelemetryHolder.reset();
  }

  @Test
  void exporterNoneWithHostOwnedReaderLeavesSpansUnmarked() {
    InMemoryMetricReader reader = InMemoryMetricReader.create();
    sdk = buildSdk("none", "always_on", reader);

    Span span = sdk.getTracer("test").spanBuilder("op").startSpan();
    span.end();

    List<SpanData> spans = spanExporter.getFinishedSpanItems();
    assertThat(spans).hasSize(1);
    assertThat(spans.get(0).getAttributes().get(SCHEMA_ATTR)).isNull();
    Collection<MetricData> metrics = reader.collectAllMetrics();
    assertThat(metrics).noneMatch(m -> m.getName().startsWith("traces.span.metrics."));
  }

  @Test
  void exporterNoneLeavesTheSamplerUnwrapped() {
    // always_off would become RECORD_ONLY if the plugin still wrapped the sampler.
    sdk = buildSdk("none", "always_off", InMemoryMetricReader.create());

    Span span = sdk.getTracer("test").spanBuilder("op").startSpan();
    assertThat(span.isRecording()).isFalse();
    span.end();
  }

  private OpenTelemetrySdk buildSdk(
      String metricsExporter, String sampler, InMemoryMetricReader reader) {
    Map<String, String> props = new HashMap<>();
    props.put("otel.metrics.exporter", metricsExporter);
    props.put("otel.traces.exporter", "none");
    props.put("otel.logs.exporter", "none");
    props.put("otel.traces.sampler", sampler);
    return AutoConfiguredOpenTelemetrySdk.builder()
        .addPropertiesSupplier(() -> props)
        // Register a real span processor so spans are recorded: newer SDKs hand out a
        // non-recording PropagatedSpan when the tracer provider has no span processors.
        .addTracerProviderCustomizer(
            (builder, config) -> builder.addSpanProcessor(SimpleSpanProcessor.create(spanExporter)))
        .addMeterProviderCustomizer(
            (builder, config) ->
                builder
                    .registerMetricReader(reader)
                    .registerView(
                        InstrumentSelector.builder().setMeterName("io.opentelemetry.jmx").build(),
                        View.builder().setAggregation(Aggregation.defaultAggregation()).build())
                    .registerView(
                        InstrumentSelector.builder().setName("*").build(),
                        View.builder().setAggregation(Aggregation.drop()).build()))
        .build()
        .getOpenTelemetrySdk();
  }
}
