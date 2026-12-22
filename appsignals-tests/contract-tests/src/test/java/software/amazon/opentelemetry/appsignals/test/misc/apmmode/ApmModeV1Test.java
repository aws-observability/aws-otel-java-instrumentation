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

package software.amazon.opentelemetry.appsignals.test.misc.apmmode;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.testcontainers.junit.jupiter.Testcontainers;
import software.amazon.opentelemetry.appsignals.test.utils.AppSignalsConstants;

/**
 * OTEL_AWS_CW_APM_MODE=v1 with an OTLP metrics exporter: the bundled plugin stays unwired, because
 * the agent jar carries it without its own SPI registrations. Spans are not marked and no span
 * metrics are exported.
 */
@Testcontainers(disabledWithoutDocker = true)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class ApmModeV1Test extends ApmModeContractTestBase {

  @Override
  protected String apmMode() {
    return "v1";
  }

  @Test
  void emitsOnlyApplicationSignalsMetrics() {
    callSuccess();

    var metrics = mockCollectorClient.getRuntimeMetrics(Set.of(AppSignalsConstants.LATENCY_METRIC));

    assertThat(scopesOf(metrics, AppSignalsConstants.LATENCY_METRIC))
        .containsExactly(APP_SIGNALS_SCOPE);
    assertThat(metrics)
        .noneMatch(m -> m.getScope().getScope().getName().equals(SPAN_METRICS_SCOPE));

    var span = serverSpan(mockCollectorClient.getTraces());
    assertThat(attributeKeys(span))
        .contains(AppSignalsConstants.AWS_LOCAL_SERVICE)
        .doesNotContain(SPAN_MARKER);
  }
}
