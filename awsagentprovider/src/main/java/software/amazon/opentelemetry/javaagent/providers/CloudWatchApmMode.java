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

import io.opentelemetry.sdk.autoconfigure.spi.ConfigProperties;
import java.util.Locale;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Which CloudWatch application performance monitoring (APM) metrics the agent emits with
 * Application Signals enabled. Set with {@code OTEL_AWS_CW_APM_MODE} or {@code
 * -Dotel.aws.cw.apm.mode}.
 *
 * <ul>
 *   <li>{@link #V1} (default): Application Signals metrics to the Application Signals endpoint
 *       (:4316). Unchanged behavior.
 *   <li>{@link #DUAL}: {@link #V1} plus the span metrics of the bundled CloudWatch plugin for
 *       OpenTelemetry ({@code traces.span.metrics.*}) through the OTLP metrics exporter (:4318).
 *   <li>{@link #V2}: only the span metrics through the OTLP metrics exporter (:4318), and traces to
 *       the OTLP endpoint (:4318). No Application Signals metrics.
 * </ul>
 *
 * <p>The mode is only read when Application Signals is enabled, and is ignored on AWS Lambda.
 */
enum CloudWatchApmMode {
  V1,
  DUAL,
  V2;

  static final String OTEL_AWS_CW_APM_MODE_CONFIG = "otel.aws.cw.apm.mode";

  private static final Logger logger = Logger.getLogger(CloudWatchApmMode.class.getName());

  /** Whether this mode emits the Application Signals metrics (AwsSpanMetricsProcessor). */
  boolean emitsApplicationSignalsMetrics() {
    return this != V2;
  }

  /** Whether this mode registers the CloudWatch plugin's span metrics. */
  boolean emitsSpanMetrics() {
    return this != V1;
  }

  /** Lower-case name, as set in {@code OTEL_AWS_CW_APM_MODE}. */
  String configValue() {
    return name().toLowerCase(Locale.ROOT);
  }

  /** Whether {@code otel.aws.cw.apm.mode} is set to a non-empty value. */
  static boolean isSet(ConfigProperties configProps) {
    String value = configProps.getString(OTEL_AWS_CW_APM_MODE_CONFIG);
    return value != null && !value.trim().isEmpty();
  }

  /**
   * Resolves the mode without logging. Unset, empty, or unknown values resolve to {@link #V1}.
   * Matching is case-insensitive.
   */
  static CloudWatchApmMode resolve(ConfigProperties configProps) {
    CloudWatchApmMode mode = parse(configProps.getString(OTEL_AWS_CW_APM_MODE_CONFIG));
    return mode != null ? mode : V1;
  }

  /** Like {@link #resolve}, but logs a warning for an unknown value. */
  static CloudWatchApmMode resolveAndWarn(ConfigProperties configProps) {
    String value = configProps.getString(OTEL_AWS_CW_APM_MODE_CONFIG);
    CloudWatchApmMode mode = parse(value);
    if (mode == null) {
      logger.log(
          Level.WARNING,
          "Invalid OTEL_AWS_CW_APM_MODE (otel.aws.cw.apm.mode) value \"{0}\"; expected v1, dual or"
              + " v2. Using v1.",
          value);
      return V1;
    }
    return mode;
  }

  // Null for an unknown value; V1 for unset or empty.
  private static CloudWatchApmMode parse(String value) {
    if (value == null || value.trim().isEmpty()) {
      return V1;
    }
    switch (value.trim().toLowerCase(Locale.ROOT)) {
      case "v1":
        return V1;
      case "dual":
        return DUAL;
      case "v2":
        return V2;
      default:
        return null;
    }
  }
}
