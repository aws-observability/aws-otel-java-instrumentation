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

import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.trace.SdkTracerProviderBuilder;
import java.util.concurrent.atomic.AtomicBoolean;
import software.amazon.opentelemetry.cloudwatch.spanmetrics.SpanMetrics;
import software.amazon.opentelemetry.cloudwatch.spanmetrics.SpanMetricsProcessor;

/**
 * Wires the CloudWatch plugin for OpenTelemetry, which the agent bundles, for {@link
 * CloudWatchApmMode#DUAL} and {@link CloudWatchApmMode#V2}. The bundled copy has no SPI
 * registrations of its own, and this class is the only ADOT code that references the plugin; in
 * {@link CloudWatchApmMode#V1} only its claim flag is read, so no plugin class is loaded.
 *
 * <p>{@link #claim()} also turns off the plugin's own autoconfigure customizer, which is still
 * discovered when the customer loads the standalone plugin jar as a javaagent extension. The
 * extension classloader delegates to the agent classloader first, so the extension's provider class
 * resolves to the bundled copy, sees the claim, and adds no second span processor or sampler
 * wrapper.
 */
final class CloudWatchSpanMetricsWiring {

  private static final AtomicBoolean claimed = new AtomicBoolean();

  /** ADOT owns the span metrics wiring for this agent. Idempotent. */
  static void claim() {
    if (claimed.compareAndSet(false, true)) {
      SpanMetrics.disableAutoConfiguration();
    }
  }

  static boolean isClaimed() {
    return claimed.get();
  }

  static SdkTracerProviderBuilder addSpanMetricsProcessor(SdkTracerProviderBuilder builder) {
    claim();
    return builder.addSpanProcessor(new SpanMetricsProcessor());
  }

  /** Hands the built SDK to the span processor so it can obtain a Meter. Only after a claim. */
  static void bindIfClaimed(OpenTelemetrySdk sdk) {
    if (claimed.get()) {
      SpanMetrics.bind(sdk);
    }
  }

  // Visible for testing.
  static void resetForTesting() {
    claimed.set(false);
  }

  private CloudWatchSpanMetricsWiring() {}
}
