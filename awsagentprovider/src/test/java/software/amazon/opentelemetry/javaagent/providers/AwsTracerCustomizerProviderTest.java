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

import static org.assertj.core.api.Assertions.assertThat;
import static software.amazon.opentelemetry.javaagent.providers.AwsTracerCustomizerProvider.SNAPSTART_SAFE_ID_GENERATOR_ENABLED_CONFIG;

import io.opentelemetry.contrib.awsxray.AwsXrayIdGenerator;
import io.opentelemetry.sdk.autoconfigure.spi.ConfigProperties;
import io.opentelemetry.sdk.autoconfigure.spi.internal.DefaultConfigProperties;
import io.opentelemetry.sdk.trace.IdGenerator;
import java.util.Collections;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AwsTracerCustomizerProviderTest {

  private static final Map<String, String> LAMBDA_ENV =
      Collections.singletonMap("AWS_LAMBDA_FUNCTION_NAME", "test-function");

  private static ConfigProperties config(Map<String, String> props) {
    return DefaultConfigProperties.createFromMap(props);
  }

  @Test
  void usesSnapStartSafeIdGeneratorOnLambdaByDefault() {
    IdGenerator idGenerator =
        AwsTracerCustomizerProvider.idGenerator(config(Collections.emptyMap()), LAMBDA_ENV);
    assertThat(idGenerator).isInstanceOf(SnapStartSafeAwsXrayIdGenerator.class);
  }

  @Test
  void usesContribIdGeneratorOutsideLambdaByDefault() {
    IdGenerator idGenerator =
        AwsTracerCustomizerProvider.idGenerator(
            config(Collections.emptyMap()), Collections.emptyMap());
    assertThat(idGenerator).isInstanceOf(AwsXrayIdGenerator.class);
  }

  @Test
  void configCanDisableSnapStartSafeIdGeneratorOnLambda() {
    IdGenerator idGenerator =
        AwsTracerCustomizerProvider.idGenerator(
            config(Collections.singletonMap(SNAPSTART_SAFE_ID_GENERATOR_ENABLED_CONFIG, "false")),
            LAMBDA_ENV);
    assertThat(idGenerator).isInstanceOf(AwsXrayIdGenerator.class);
  }

  @Test
  void configCanEnableSnapStartSafeIdGeneratorOutsideLambda() {
    IdGenerator idGenerator =
        AwsTracerCustomizerProvider.idGenerator(
            config(Collections.singletonMap(SNAPSTART_SAFE_ID_GENERATOR_ENABLED_CONFIG, "true")),
            Collections.emptyMap());
    assertThat(idGenerator).isInstanceOf(SnapStartSafeAwsXrayIdGenerator.class);
  }
}
