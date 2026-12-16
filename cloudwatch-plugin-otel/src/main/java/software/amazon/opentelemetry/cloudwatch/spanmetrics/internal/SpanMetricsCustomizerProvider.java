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
import io.opentelemetry.sdk.autoconfigure.spi.internal.AutoConfigureListener;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;
import software.amazon.opentelemetry.cloudwatch.spanmetrics.AlwaysRecordSampler;
import software.amazon.opentelemetry.cloudwatch.spanmetrics.SpanMetricsProcessor;

/**
 * Discovered by SDK autoconfigure (javaagent, Spring starter, or plain autoconfigure): wraps the
 * resolved sampler, registers the span processor, and binds the built SDK so the processor can
 * obtain a Meter.
 *
 * <p>A distribution that bundles the plugin and wires it itself calls {@link
 * software.amazon.opentelemetry.cloudwatch.spanmetrics.SpanMetrics#disableAutoConfiguration()}; the
 * provider then does nothing, so loading the plugin again as an extension cannot double the span
 * metrics or the sampler wrapping.
 *
 * <p>The provider runs last ({@link #order()}): a distribution that disables the auto-wiring from
 * its own sampler customizer has then done so before this provider's sampler customizer checks it.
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

  private final AtomicBoolean hostManagedLogged = new AtomicBoolean();

  @Override
  public void customize(AutoConfigurationCustomizer autoConfiguration) {
    autoConfiguration.addSamplerCustomizer(
        (sampler, config) ->
            HostWiring.isHostManaged() ? sampler : AlwaysRecordSampler.create(sampler));
    autoConfiguration.addTracerProviderCustomizer(
        (tracerProvider, config) -> {
          if (HostWiring.isHostManaged()) {
            logHostManagedOnce();
            return tracerProvider;
          }
          return tracerProvider.addSpanProcessor(new SpanMetricsProcessor());
        });
  }

  /**
   * Runs after every other customizer provider (autoconfigure applies them in ascending order), so
   * a distribution's {@link
   * software.amazon.opentelemetry.cloudwatch.spanmetrics.SpanMetrics#disableAutoConfiguration()}
   * call from its own sampler customizer is seen here.
   */
  @Override
  public int order() {
    return Integer.MAX_VALUE;
  }

  @Override
  public void afterAutoConfigure(OpenTelemetrySdk sdk) {
    OpenTelemetryHolder.set(sdk);
  }

  private void logHostManagedOnce() {
    if (hostManagedLogged.compareAndSet(false, true)) {
      logger.info(
          "Span metrics: wired by the host distribution, which bundles this plugin; the plugin's"
              + " own autoconfiguration is skipped so span metrics are produced once.");
    }
  }
}
