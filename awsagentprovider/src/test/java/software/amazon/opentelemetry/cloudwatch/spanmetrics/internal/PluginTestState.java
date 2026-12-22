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

/**
 * Test-only access to the CloudWatch plugin's per-classloader state, so ADOT tests that build
 * several SDKs in one JVM start from an unbound, auto-wiring plugin each time.
 */
public final class PluginTestState {

  public static void reset() {
    HostWiring.reset();
    OpenTelemetryHolder.reset();
  }

  public static boolean isHostManaged() {
    return HostWiring.isHostManaged();
  }

  private PluginTestState() {}
}
