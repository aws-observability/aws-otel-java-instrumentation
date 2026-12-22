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

import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.trace.v1.Span;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import software.amazon.opentelemetry.appsignals.test.base.ContractTestBase;
import software.amazon.opentelemetry.appsignals.test.utils.ResourceScopeMetric;
import software.amazon.opentelemetry.appsignals.test.utils.ResourceScopeSpan;

/**
 * OTEL_AWS_CW_APM_MODE with the agent's bundled CloudWatch plugin (no extension). The mock
 * collector receives both the Application Signals metrics and the OTLP metrics exporter output, so
 * the tests tell them apart by instrumentation scope.
 */
abstract class ApmModeContractTestBase extends ContractTestBase {

  static final String SPAN_METRICS_SCOPE = "cloudwatch.plugin.otel.span_metrics";
  static final String SPAN_METRICS_CALLS = "traces.span.metrics.calls";
  static final String APP_SIGNALS_SCOPE = "AwsSpanMetricsProcessor";
  static final String SPAN_MARKER = "aws.otel.span.metrics.schema";

  protected abstract String apmMode();

  @Override
  protected String getApplicationImageName() {
    return "aws-appsignals-tests-http-server-spring-mvc";
  }

  @Override
  protected String getApplicationWaitPattern() {
    return ".*Started Application.*";
  }

  @Override
  protected String getApplicationOtelServiceName() {
    return "apm-mode-" + apmMode();
  }

  @Override
  protected Map<String, String> getApplicationExtraEnvironmentVariables() {
    // The base configuration sets OTEL_METRICS_EXPORTER=none explicitly; the mode would otherwise
    // default it to otlp. Point the OTLP metrics exporter at the mock collector (gRPC, like the
    // rest of the contract tests).
    return Map.of(
        "OTEL_AWS_CW_APM_MODE",
        apmMode(),
        "OTEL_METRICS_EXPORTER",
        "otlp",
        "OTEL_EXPORTER_OTLP_METRICS_ENDPOINT",
        COLLECTOR_HTTP_ENDPOINT);
  }

  void callSuccess() {
    var response = appClient.get("/success").aggregate().join();
    assertThat(response.status().isSuccess()).isTrue();
  }

  static Set<String> scopesOf(List<ResourceScopeMetric> metrics, String metricName) {
    return metrics.stream()
        .filter(m -> m.getMetric().getName().equals(metricName))
        .map(m -> m.getScope().getScope().getName())
        .collect(Collectors.toSet());
  }

  static Span serverSpan(List<ResourceScopeSpan> traces) {
    return traces.stream()
        .map(ResourceScopeSpan::getSpan)
        .filter(s -> s.getName().equals("GET /success"))
        .filter(s -> s.getKind() == Span.SpanKind.SPAN_KIND_SERVER)
        .findFirst()
        .orElseThrow();
  }

  static Set<String> attributeKeys(Span span) {
    return span.getAttributesList().stream().map(KeyValue::getKey).collect(Collectors.toSet());
  }
}
