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

import io.opentelemetry.contrib.awsxray.AwsXrayIdGenerator;
import io.opentelemetry.sdk.autoconfigure.spi.AutoConfigurationCustomizer;
import io.opentelemetry.sdk.autoconfigure.spi.AutoConfigurationCustomizerProvider;
import io.opentelemetry.sdk.autoconfigure.spi.ConfigProperties;
import io.opentelemetry.sdk.trace.IdGenerator;
import java.util.Map;
import java.util.logging.Logger;

public class AwsTracerCustomizerProvider implements AutoConfigurationCustomizerProvider {
  /**
   * Opt in or out of the CSPRNG-backed, SnapStart-safe ID generator. When unset, it is used in AWS
   * Lambda environments only, where Lambda SnapStart can snapshot and replay {@link
   * java.util.concurrent.ThreadLocalRandom} state. See {@link SnapStartSafeAwsXrayIdGenerator}.
   */
  static final String SNAPSTART_SAFE_ID_GENERATOR_ENABLED_CONFIG =
      "otel.aws.snapstart.safe.id.generator.enabled";

  private static final String AWS_LAMBDA_FUNCTION_NAME_ENV = "AWS_LAMBDA_FUNCTION_NAME";

  private static final Logger logger =
      Logger.getLogger(AwsTracerCustomizerProvider.class.getName());

  static {
    if (System.getProperty("otel.aws.imds.endpointOverride") == null) {
      String overrideFromEnv = System.getenv("OTEL_AWS_IMDS_ENDPOINT_OVERRIDE");
      if (overrideFromEnv != null) {
        System.setProperty("otel.aws.imds.endpointOverride", overrideFromEnv);
      }
    }
  }

  @Override
  public void customize(AutoConfigurationCustomizer autoConfiguration) {
    autoConfiguration.addTracerProviderCustomizer(
        (tracerProviderBuilder, configProps) ->
            tracerProviderBuilder.setIdGenerator(idGenerator(configProps, System.getenv())));
  }

  static IdGenerator idGenerator(ConfigProperties configProps, Map<String, String> env) {
    // Default to the CSPRNG-backed generator on Lambda. Gating on
    // AWS_LAMBDA_INITIALIZATION_TYPE=snap-start instead would miss every other snapshot-based
    // initialization mode, and the extra cost per span is negligible next to an invocation.
    boolean snapStartSafe =
        configProps.getBoolean(
            SNAPSTART_SAFE_ID_GENERATOR_ENABLED_CONFIG,
            env.get(AWS_LAMBDA_FUNCTION_NAME_ENV) != null);
    if (!snapStartSafe) {
      return AwsXrayIdGenerator.getInstance();
    }
    logger.fine(
        "Using the CSPRNG-backed X-Ray ID generator so that trace and span IDs stay unique across"
            + " Lambda SnapStart restores.");
    return SnapStartSafeAwsXrayIdGenerator.getInstance();
  }
}
