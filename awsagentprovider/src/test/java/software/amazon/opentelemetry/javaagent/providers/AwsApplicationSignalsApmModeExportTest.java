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

import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.metrics.v1.Metric;
import io.opentelemetry.proto.metrics.v1.NumberDataPoint;
import io.opentelemetry.proto.metrics.v1.ResourceMetrics;
import io.opentelemetry.proto.metrics.v1.ScopeMetrics;
import io.opentelemetry.proto.trace.v1.ResourceSpans;
import io.opentelemetry.proto.trace.v1.ScopeSpans;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.autoconfigure.AutoConfiguredOpenTelemetrySdk;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.opentelemetry.cloudwatch.spanmetrics.internal.PluginTestState;

/**
 * Builds the SDK through autoconfigure, the way the agent does, with two in-process OTLP/HTTP
 * receivers standing in for the CloudWatch agent's Application Signals port (:4316) and OTLP port
 * (:4318), and checks which one receives which metrics and spans in each OTEL_AWS_CW_APM_MODE.
 *
 * <p>The CloudWatch plugin is on this test classpath with its own SPI registrations, so the dual
 * and v2 tests also cover the customer loading the standalone plugin jar as an extension next to
 * the bundled copy: span metrics must be counted once and the sampler wrapped once. In v1 that SPI
 * wires the plugin in this test, unlike in the agent jar, which bundles the plugin without it
 * (ApmModeV1Test covers the agent jar).
 */
class AwsApplicationSignalsApmModeExportTest {

  private static final int SPANS = 5;
  private static final int FAULTS = 2;
  private static final String SPAN_METRICS_SCOPE = "cloudwatch.plugin.otel.span_metrics";
  private static final String APP_SIGNALS_SCOPE = "AwsSpanMetricsProcessor";
  private static final String SPAN_MARKER = "aws.otel.span.metrics.schema";

  private Receiver appSignalsPort;
  private Receiver otlpPort;

  @BeforeEach
  void setUp() throws IOException {
    CloudWatchSpanMetricsWiring.resetForTesting();
    PluginTestState.reset();
    appSignalsPort = new Receiver();
    otlpPort = new Receiver();
  }

  @AfterEach
  void tearDown() {
    appSignalsPort.close();
    otlpPort.close();
    CloudWatchSpanMetricsWiring.resetForTesting();
    PluginTestState.reset();
  }

  @Test
  void v1SendsOnlyApplicationSignalsMetrics() throws Exception {
    run("v1", appSignalsPort);

    assertThat(sum(appSignalsPort, APP_SIGNALS_SCOPE, "Latency")).isEqualTo(SPANS);
    assertThat(faults(appSignalsPort)).isEqualTo(FAULTS);
    assertThat(otlpPort.metrics).isEmpty();
    assertThat(appSignalsPort.spanCount()).isEqualTo(SPANS);
    assertThat(PluginTestState.isHostManaged()).isFalse();
  }

  @Test
  void dualSendsBothWithMatchingCounts() throws Exception {
    OpenTelemetrySdk sdk = run("dual", appSignalsPort);

    assertThat(sum(appSignalsPort, APP_SIGNALS_SCOPE, "Latency")).isEqualTo(SPANS);
    assertThat(faults(appSignalsPort)).isEqualTo(FAULTS);
    // Counted once although the plugin's own customizer is also on the classpath.
    assertThat(sum(otlpPort, SPAN_METRICS_SCOPE, "traces.span.metrics.calls")).isEqualTo(SPANS);
    assertThat(scopes(appSignalsPort)).doesNotContain(SPAN_METRICS_SCOPE);
    assertThat(appSignalsPort.spanCount()).isEqualTo(SPANS);
    assertThat(appSignalsPort.spanAttributeKeys()).contains(SPAN_MARKER, "aws.local.service");
    assertSamplerWrappedOnce(sdk);
  }

  @Test
  void v2SendsOnlySpanMetricsAndTracesToTheOtlpPort() throws Exception {
    OpenTelemetrySdk sdk = run("v2", otlpPort);

    assertThat(appSignalsPort.metrics).isEmpty();
    assertThat(appSignalsPort.spanCount()).isZero();
    assertThat(sum(otlpPort, SPAN_METRICS_SCOPE, "traces.span.metrics.calls")).isEqualTo(SPANS);
    assertThat(scopes(otlpPort)).doesNotContain(APP_SIGNALS_SCOPE);
    assertThat(otlpPort.spanCount()).isEqualTo(SPANS);
    // AwsMetricAttributesSpanExporter still adds the aws.* attributes.
    assertThat(otlpPort.spanAttributeKeys()).contains(SPAN_MARKER, "aws.local.service");
    assertSamplerWrappedOnce(sdk);
  }

  @Test
  void dualWithExplicitNoneKeepsTheExtensionOut() throws Exception {
    // OTEL_METRICS_EXPORTER=none with runtime metrics on: the MeterProvider has a reader that
    // drops the span metrics, so the plugin's own customizer must not mark spans either.
    Map<String, String> extra = new HashMap<>();
    extra.put("otel.metrics.exporter", "none");
    extra.put("otel.aws.application.signals.runtime.enabled", "true");
    OpenTelemetrySdk sdk = run("dual", appSignalsPort, extra);

    assertThat(sum(appSignalsPort, APP_SIGNALS_SCOPE, "Latency")).isEqualTo(SPANS);
    assertThat(otlpPort.metrics).isEmpty();
    assertThat(appSignalsPort.spanCount()).isEqualTo(SPANS);
    assertThat(appSignalsPort.spanAttributeKeys()).doesNotContain(SPAN_MARKER);
    assertSamplerWrappedOnce(sdk);
  }

  private OpenTelemetrySdk run(String mode, Receiver tracesReceiver) throws Exception {
    return run(mode, tracesReceiver, Collections.emptyMap());
  }

  private OpenTelemetrySdk run(String mode, Receiver tracesReceiver, Map<String, String> extra)
      throws Exception {
    Map<String, String> props = new HashMap<>();
    props.put("otel.aws.application.signals.enabled", "true");
    props.put("otel.aws.application.signals.runtime.enabled", "false");
    props.put("otel.aws.cw.apm.mode", mode);
    props.put("otel.service.name", "apm-mode-test");
    // Not the X-Ray sampler: it would poll localhost:2000. AlwaysRecordSampler wraps any sampler.
    props.put("otel.traces.sampler", "parentbased_always_on");
    props.put(
        "otel.java.disabled.resource.providers",
        "io.opentelemetry.contrib.aws.resource.Ec2ResourceProvider,"
            + "io.opentelemetry.contrib.aws.resource.EcsResourceProvider,"
            + "io.opentelemetry.contrib.aws.resource.EksResourceProvider,"
            + "io.opentelemetry.contrib.aws.resource.BeanstalkResourceProvider");
    props.put("otel.aws.application.signals.exporter.endpoint", appSignalsPort.url("/v1/metrics"));
    props.put("otel.exporter.otlp.metrics.endpoint", otlpPort.url("/v1/metrics"));
    props.put("otel.exporter.otlp.traces.endpoint", tracesReceiver.url("/v1/traces"));
    props.putAll(extra);

    AutoConfiguredOpenTelemetrySdk autoConfigured =
        AutoConfiguredOpenTelemetrySdk.builder().addPropertiesSupplier(() -> props).build();
    // What the javaagent does after building the SDK.
    new AwsSpanMetricsBindingAgentListener().afterAgent(autoConfigured);
    OpenTelemetrySdk sdk = autoConfigured.getOpenTelemetrySdk();

    Tracer tracer = sdk.getTracer("apm-mode-test");
    for (int i = 0; i < SPANS; i++) {
      Span span = tracer.spanBuilder("GET /orders").setSpanKind(SpanKind.SERVER).startSpan();
      span.setAttribute("http.request.method", "GET");
      span.setAttribute("http.route", "/orders");
      if (i < FAULTS) {
        span.setAttribute("http.response.status_code", 500L);
        span.setStatus(StatusCode.ERROR);
      } else {
        span.setAttribute("http.response.status_code", 200L);
      }
      span.end();
    }
    // Flushes the span exporter and, through AwsSpanMetricsProcessor, its own MeterProvider.
    sdk.getSdkTracerProvider().forceFlush().join(10, TimeUnit.SECONDS);
    // Shutdown exports the (cumulative) OTLP metrics exactly once.
    sdk.close();
    return sdk;
  }

  private static void assertSamplerWrappedOnce(OpenTelemetrySdk sdk) {
    Sampler sampler = sdk.getSdkTracerProvider().getSampler();
    assertThat(sampler).isInstanceOf(AlwaysRecordSampler.class);
    String description = sampler.getDescription();
    assertThat(description.indexOf("AlwaysRecordSampler"))
        .isEqualTo(description.lastIndexOf("AlwaysRecordSampler"));
  }

  private static List<String> scopes(Receiver receiver) {
    return receiver.metrics.stream()
        .flatMap(r -> r.getResourceMetricsList().stream())
        .flatMap(rm -> rm.getScopeMetricsList().stream())
        .map(sm -> sm.getScope().getName())
        .distinct()
        .collect(Collectors.toList());
  }

  /** Sum over all exported points of a metric: counter values, or histogram counts. */
  private static long sum(Receiver receiver, String scope, String metricName) {
    long total = 0;
    for (ExportMetricsServiceRequest request : receiver.metrics) {
      for (ResourceMetrics rm : request.getResourceMetricsList()) {
        for (ScopeMetrics sm : rm.getScopeMetricsList()) {
          if (!sm.getScope().getName().equals(scope)) {
            continue;
          }
          for (Metric metric : sm.getMetricsList()) {
            if (!metric.getName().equals(metricName)) {
              continue;
            }
            total += pointsTotal(metric);
          }
        }
      }
    }
    return total;
  }

  /** Application Signals records Fault as a 0/1 histogram: the sum is the fault count. */
  private static long faults(Receiver receiver) {
    double total = 0;
    for (ExportMetricsServiceRequest request : receiver.metrics) {
      for (ResourceMetrics rm : request.getResourceMetricsList()) {
        for (ScopeMetrics sm : rm.getScopeMetricsList()) {
          for (Metric metric : sm.getMetricsList()) {
            if (sm.getScope().getName().equals(APP_SIGNALS_SCOPE)
                && metric.getName().equals("Fault")) {
              total +=
                  metric.getExponentialHistogram().getDataPointsList().stream()
                      .mapToDouble(p -> p.getSum())
                      .sum();
            }
          }
        }
      }
    }
    return (long) total;
  }

  private static long pointsTotal(Metric metric) {
    switch (metric.getDataCase()) {
      case SUM:
        return metric.getSum().getDataPointsList().stream()
            .mapToLong(AwsApplicationSignalsApmModeExportTest::asLong)
            .sum();
      case GAUGE:
        return metric.getGauge().getDataPointsList().stream()
            .mapToLong(AwsApplicationSignalsApmModeExportTest::asLong)
            .sum();
      case HISTOGRAM:
        return metric.getHistogram().getDataPointsList().stream()
            .mapToLong(p -> p.getCount())
            .sum();
      case EXPONENTIAL_HISTOGRAM:
        return metric.getExponentialHistogram().getDataPointsList().stream()
            .mapToLong(p -> p.getCount())
            .sum();
      default:
        return 0;
    }
  }

  private static long asLong(NumberDataPoint point) {
    return point.getValueCase() == NumberDataPoint.ValueCase.AS_INT
        ? point.getAsInt()
        : (long) point.getAsDouble();
  }

  /** Minimal OTLP/HTTP protobuf receiver on 127.0.0.1. */
  private static final class Receiver {
    final List<ExportMetricsServiceRequest> metrics =
        Collections.synchronizedList(new ArrayList<>());
    final List<ExportTraceServiceRequest> traces = Collections.synchronizedList(new ArrayList<>());
    private final HttpServer server;

    Receiver() throws IOException {
      server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
      server.createContext(
          "/v1/metrics",
          exchange -> {
            metrics.add(ExportMetricsServiceRequest.parseFrom(read(exchange.getRequestBody())));
            respond(exchange);
          });
      server.createContext(
          "/v1/traces",
          exchange -> {
            traces.add(ExportTraceServiceRequest.parseFrom(read(exchange.getRequestBody())));
            respond(exchange);
          });
      server.start();
    }

    String url(String path) {
      return "http://127.0.0.1:" + server.getAddress().getPort() + path;
    }

    long spanCount() {
      return traces.stream()
          .flatMap(r -> r.getResourceSpansList().stream())
          .flatMap(rs -> rs.getScopeSpansList().stream())
          .mapToLong(ScopeSpans::getSpansCount)
          .sum();
    }

    List<String> spanAttributeKeys() {
      List<String> keys = new ArrayList<>();
      for (ExportTraceServiceRequest request : traces) {
        for (ResourceSpans rs : request.getResourceSpansList()) {
          for (ScopeSpans ss : rs.getScopeSpansList()) {
            ss.getSpansList()
                .forEach(
                    s -> s.getAttributesList().stream().map(KeyValue::getKey).forEach(keys::add));
          }
        }
      }
      return keys;
    }

    void close() {
      server.stop(0);
    }

    private static byte[] read(InputStream in) throws IOException {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buffer = new byte[8192];
      int n;
      while ((n = in.read(buffer)) != -1) {
        out.write(buffer, 0, n);
      }
      return out.toByteArray();
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange) throws IOException {
      exchange.getResponseHeaders().add("Content-Type", "application/x-protobuf");
      exchange.sendResponseHeaders(200, -1);
      exchange.close();
    }
  }
}
