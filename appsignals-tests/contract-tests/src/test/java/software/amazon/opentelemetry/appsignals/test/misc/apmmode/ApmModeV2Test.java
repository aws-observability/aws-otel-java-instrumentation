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

/** OTEL_AWS_CW_APM_MODE=v2: only the plugin span metrics; spans keep the aws.* attributes. */
@Testcontainers(disabledWithoutDocker = true)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class ApmModeV2Test extends ApmModeContractTestBase {

  @Override
  protected String apmMode() {
    return "v2";
  }

  @Test
  void emitsOnlySpanMetrics() {
    callSuccess();

    var metrics = mockCollectorClient.getRuntimeMetrics(Set.of(SPAN_METRICS_CALLS));

    assertThat(scopesOf(metrics, SPAN_METRICS_CALLS)).containsExactly(SPAN_METRICS_SCOPE);
    assertThat(metrics)
        .noneMatch(m -> m.getScope().getScope().getName().equals(APP_SIGNALS_SCOPE))
        .noneMatch(
            m ->
                Set.of(
                        AppSignalsConstants.LATENCY_METRIC,
                        AppSignalsConstants.ERROR_METRIC,
                        AppSignalsConstants.FAULT_METRIC)
                    .contains(m.getMetric().getName()));

    var span = serverSpan(mockCollectorClient.getTraces());
    assertThat(attributeKeys(span)).contains(SPAN_MARKER, AppSignalsConstants.AWS_LOCAL_SERVICE);
  }
}
