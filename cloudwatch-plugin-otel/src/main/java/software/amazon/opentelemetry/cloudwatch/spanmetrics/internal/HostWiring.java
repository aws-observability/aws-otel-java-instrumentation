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

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Records that a host distribution bundles the plugin and wires span metrics itself (see {@link
 * software.amazon.opentelemetry.cloudwatch.spanmetrics.SpanMetrics#disableAutoConfiguration()}).
 * Per classloader, like {@link OpenTelemetryHolder}.
 *
 * <p>This class is internal and not part of the public API.
 */
public final class HostWiring {

  private static final AtomicBoolean hostManaged = new AtomicBoolean();

  public static void markHostManaged() {
    hostManaged.set(true);
  }

  public static boolean isHostManaged() {
    return hostManaged.get();
  }

  // Visible for testing.
  static void reset() {
    hostManaged.set(false);
  }

  private HostWiring() {}
}
