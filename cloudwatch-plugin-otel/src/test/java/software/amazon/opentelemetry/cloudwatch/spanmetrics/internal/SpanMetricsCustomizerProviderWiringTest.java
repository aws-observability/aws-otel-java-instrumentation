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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import io.opentelemetry.sdk.autoconfigure.spi.AutoConfigurationCustomizer;
import io.opentelemetry.sdk.autoconfigure.spi.ConfigProperties;
import io.opentelemetry.sdk.autoconfigure.spi.internal.DefaultConfigProperties;
import io.opentelemetry.sdk.trace.SdkTracerProviderBuilder;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import java.util.Collections;
import java.util.function.BiFunction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.opentelemetry.cloudwatch.spanmetrics.AlwaysRecordSampler;
import software.amazon.opentelemetry.cloudwatch.spanmetrics.SpanMetricsProcessor;

class SpanMetricsCustomizerProviderWiringTest {

  private BiFunction<Sampler, ConfigProperties, Sampler> samplerCustomizer;
  private BiFunction<SdkTracerProviderBuilder, ConfigProperties, SdkTracerProviderBuilder>
      tracerProviderCustomizer;

  @BeforeEach
  @SuppressWarnings("unchecked")
  void captureCustomizers() {
    AutoConfigurationCustomizer customizer = mock(AutoConfigurationCustomizer.class);
    new SpanMetricsCustomizerProvider().customize(customizer);
    ArgumentCaptor<BiFunction<Sampler, ConfigProperties, Sampler>> sampler =
        ArgumentCaptor.forClass(BiFunction.class);
    ArgumentCaptor<BiFunction<SdkTracerProviderBuilder, ConfigProperties, SdkTracerProviderBuilder>>
        tracerProvider = ArgumentCaptor.forClass(BiFunction.class);
    verify(customizer).addSamplerCustomizer(sampler.capture());
    verify(customizer).addTracerProviderCustomizer(tracerProvider.capture());
    samplerCustomizer = sampler.getValue();
    tracerProviderCustomizer = tracerProvider.getValue();
  }

  @Test
  void runsAfterOtherCustomizerProviders() {
    assertThat(new SpanMetricsCustomizerProvider().order()).isEqualTo(Integer.MAX_VALUE);
  }

  @Test
  void defaultExporterWiresSamplerAndProcessor() {
    ConfigProperties config = config(null);
    Sampler sampler = Sampler.alwaysOn();

    assertThat(samplerCustomizer.apply(sampler, config)).isInstanceOf(AlwaysRecordSampler.class);

    SdkTracerProviderBuilder builder = mock(SdkTracerProviderBuilder.class);
    tracerProviderCustomizer.apply(builder, config);
    verify(builder).addSpanProcessor(any(SpanMetricsProcessor.class));
  }

  @Test
  void otlpExporterWiresSamplerAndProcessor() {
    ConfigProperties config = config("otlp");

    assertThat(samplerCustomizer.apply(Sampler.alwaysOn(), config))
        .isInstanceOf(AlwaysRecordSampler.class);

    SdkTracerProviderBuilder builder = mock(SdkTracerProviderBuilder.class);
    tracerProviderCustomizer.apply(builder, config);
    verify(builder).addSpanProcessor(any(SpanMetricsProcessor.class));
  }

  @Test
  void exporterNoneWiresNothing() {
    ConfigProperties config = config("none");
    Sampler sampler = Sampler.alwaysOn();

    assertThat(samplerCustomizer.apply(sampler, config)).isSameAs(sampler);

    SdkTracerProviderBuilder builder = mock(SdkTracerProviderBuilder.class);
    assertThat(tracerProviderCustomizer.apply(builder, config)).isSameAs(builder);
    verify(builder, never()).addSpanProcessor(any());
  }

  @Test
  void doesNotRewrapItsOwnSampler() {
    Sampler wrapped = AlwaysRecordSampler.create(Sampler.alwaysOff());
    assertThat(samplerCustomizer.apply(wrapped, config("otlp"))).isSameAs(wrapped);
  }

  @Test
  void doesNotRewrapAdotAlwaysRecordSampler() {
    Sampler adot =
        new software.amazon.opentelemetry.javaagent.providers.AlwaysRecordSampler(
            Sampler.alwaysOff());
    assertThat(samplerCustomizer.apply(adot, config("otlp"))).isSameAs(adot);
  }

  private static ConfigProperties config(String metricsExporter) {
    return DefaultConfigProperties.createFromMap(
        metricsExporter == null
            ? Collections.emptyMap()
            : Collections.singletonMap("otel.metrics.exporter", metricsExporter));
  }
}
