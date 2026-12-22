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

import io.opentelemetry.javaagent.extension.AgentListener;
import io.opentelemetry.sdk.autoconfigure.AutoConfiguredOpenTelemetrySdk;

/**
 * Supplies the agent's built SDK to the bundled CloudWatch plugin's span processor when {@code
 * OTEL_AWS_CW_APM_MODE} is dual or v2 (ADOT claimed the span metrics wiring). Does nothing in v1.
 */
public final class AwsSpanMetricsBindingAgentListener implements AgentListener {

  @Override
  public void afterAgent(AutoConfiguredOpenTelemetrySdk autoConfiguredOpenTelemetrySdk) {
    if (CloudWatchSpanMetricsWiring.isClaimed()) {
      CloudWatchSpanMetricsWiring.bindIfClaimed(
          autoConfiguredOpenTelemetrySdk.getOpenTelemetrySdk());
    }
  }
}
