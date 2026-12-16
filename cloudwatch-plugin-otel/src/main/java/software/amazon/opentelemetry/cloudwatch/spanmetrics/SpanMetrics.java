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

package software.amazon.opentelemetry.cloudwatch.spanmetrics;

import io.opentelemetry.api.OpenTelemetry;
import software.amazon.opentelemetry.cloudwatch.spanmetrics.internal.HostWiring;
import software.amazon.opentelemetry.cloudwatch.spanmetrics.internal.OpenTelemetryHolder;

/**
 * Entry point for manual SDK setups. After building the {@link OpenTelemetry} instance, call {@link
 * #bind(OpenTelemetry)} so {@link SpanMetricsProcessor} can obtain a Meter. Auto-configured and
 * javaagent setups do this automatically and do not need to call it.
 */
public final class SpanMetrics {

  /** Supplies the fully-built OpenTelemetry instance the span processor records into. */
  public static void bind(OpenTelemetry openTelemetry) {
    OpenTelemetryHolder.set(openTelemetry);
  }

  /**
   * For distributions that bundle the plugin and register {@link SpanMetricsProcessor} and a
   * record-forcing sampler themselves. Stops the plugin's autoconfigure customizer from wrapping
   * the sampler or adding a span processor, so span metrics are produced once even when the plugin
   * is also loaded as a javaagent extension. Call it before the SDK applies its sampler and tracer
   * provider customizers (for example from a customizer that runs before the plugin's). The
   * distribution is then also responsible for {@link #bind(OpenTelemetry)}.
   */
  public static void disableAutoConfiguration() {
    HostWiring.markHostManaged();
  }

  private SpanMetrics() {}
}
