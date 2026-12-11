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

import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.autoconfigure.spi.AutoConfigurationCustomizer;
import io.opentelemetry.sdk.autoconfigure.spi.AutoConfigurationCustomizerProvider;
import io.opentelemetry.sdk.autoconfigure.spi.ConfigProperties;
import io.opentelemetry.sdk.autoconfigure.spi.internal.AutoConfigureListener;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;
import software.amazon.opentelemetry.cloudwatch.spanmetrics.AlwaysRecordSampler;
import software.amazon.opentelemetry.cloudwatch.spanmetrics.SpanMetricsProcessor;

/**
 * Discovered by SDK autoconfigure (javaagent, Spring starter, or plain autoconfigure): wraps the
 * resolved sampler, registers the span processor, and binds the built SDK so the processor can
 * obtain a Meter.
 *
 * <p>When {@code otel.metrics.exporter} is {@code none} the plugin does not wire itself in (no
 * sampler wrapping, no span processor). A host can still own a {@code MeterProvider} with readers
 * of its own in that case: for example a distro that exports only an allowlisted instrumentation
 * scope and drops every other instrument through a view. The meter is then not the API no-op meter,
 * so the processor's runtime no-op check cannot tell that span metrics would be discarded, and
 * stamping the dedup marker would leave no producer for the metric. The configured exporter is the
 * reliable signal.
 *
 * <p>A distribution that bundles the plugin and wires it itself calls {@link
 * software.amazon.opentelemetry.cloudwatch.spanmetrics.SpanMetrics#disableAutoConfiguration()}; the
 * provider then does nothing, so loading the plugin again as an extension cannot double the span
 * metrics or the sampler wrapping.
 *
 * <p>The provider runs last ({@link #order()}) so it wraps the fully resolved sampler produced by
 * the host and any distro customizers, instead of handing them a wrapper they do not recognize.
 *
 * <p>{@link AutoConfigureListener} is the only post-build hook that fires for plain autoconfigure
 * (no agent). It lives in an {@code .internal} package with no stable-API equivalent; revisit if
 * OpenTelemetry promotes a stable one.
 *
 * <p>This class is internal and not part of the public API.
 */
public final class SpanMetricsCustomizerProvider
    implements AutoConfigurationCustomizerProvider, AutoConfigureListener {

  private static final Logger logger =
      Logger.getLogger(SpanMetricsCustomizerProvider.class.getName());

  static final String METRICS_EXPORTER_CONFIG = "otel.metrics.exporter";

  // Record-forcing samplers from other artifacts with the same DROP -> RECORD_ONLY contract as
  // ours.
  // Wrapping one again is a functional no-op that only adds a call per span, so it is left as-is.
  // Matched by class name because the plugin must not depend on those artifacts.
  private static final Set<String> RECORD_FORCING_SAMPLER_CLASSES =
      Collections.singleton(
          // AWS Distro for OpenTelemetry (ADOT) Java agent, enabled with Application Signals.
          "software.amazon.opentelemetry.javaagent.providers.AlwaysRecordSampler");

  private final AtomicBoolean disabledLogged = new AtomicBoolean();
  private final AtomicBoolean hostManagedLogged = new AtomicBoolean();

  @Override
  public void customize(AutoConfigurationCustomizer autoConfiguration) {
    autoConfiguration.addSamplerCustomizer(
        (sampler, config) ->
            HostWiring.isHostManaged() || isMetricsExportDisabled(config)
                ? sampler
                : wrapSampler(sampler));
    autoConfiguration.addTracerProviderCustomizer(
        (tracerProvider, config) -> {
          if (HostWiring.isHostManaged()) {
            logHostManagedOnce();
            return tracerProvider;
          }
          if (isMetricsExportDisabled(config)) {
            logDisabledOnce();
            return tracerProvider;
          }
          return tracerProvider.addSpanProcessor(new SpanMetricsProcessor());
        });
  }

  /**
   * Runs after every other customizer provider (autoconfigure applies them in ascending order), so
   * the sampler wrapped here is the one the host and distros finished configuring.
   */
  @Override
  public int order() {
    return Integer.MAX_VALUE;
  }

  @Override
  public void afterAutoConfigure(OpenTelemetrySdk sdk) {
    OpenTelemetryHolder.set(sdk);
  }

  static boolean isMetricsExportDisabled(ConfigProperties config) {
    return config.getList(METRICS_EXPORTER_CONFIG).contains("none");
  }

  static Sampler wrapSampler(Sampler sampler) {
    if (sampler instanceof AlwaysRecordSampler
        || RECORD_FORCING_SAMPLER_CLASSES.contains(sampler.getClass().getName())) {
      return sampler;
    }
    return AlwaysRecordSampler.create(sampler);
  }

  private void logHostManagedOnce() {
    if (hostManagedLogged.compareAndSet(false, true)) {
      logger.info(
          "Span metrics: wired by the host distribution, which bundles this plugin; the plugin's"
              + " own autoconfiguration is skipped so span metrics are produced once.");
    }
  }

  private void logDisabledOnce() {
    if (disabledLogged.compareAndSet(false, true)) {
      logger.info(
          "Span metrics: disabled because "
              + METRICS_EXPORTER_CONFIG
              + "=none. Spans are not marked, so downstream span-metric generation still applies."
              + " Set OTEL_METRICS_EXPORTER (for example otlp) to enable in-process span metrics.");
    }
  }
}
