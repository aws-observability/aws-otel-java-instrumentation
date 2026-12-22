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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static software.amazon.opentelemetry.javaagent.providers.AwsApplicationSignalsCustomizerProvider.APPLICATION_SIGNALS_ENABLED_CONFIG;
import static software.amazon.opentelemetry.javaagent.providers.AwsApplicationSignalsCustomizerProvider.OTEL_EXPORTER_OTLP_METRICS_ENDPOINT;
import static software.amazon.opentelemetry.javaagent.providers.AwsApplicationSignalsCustomizerProvider.OTEL_EXPORTER_OTLP_METRICS_PROTOCOL;
import static software.amazon.opentelemetry.javaagent.providers.AwsApplicationSignalsCustomizerProvider.OTEL_EXPORTER_OTLP_TRACES_ENDPOINT;
import static software.amazon.opentelemetry.javaagent.providers.AwsApplicationSignalsCustomizerProvider.OTEL_METRICS_EXPORTER;
import static software.amazon.opentelemetry.javaagent.providers.CloudWatchApmMode.OTEL_AWS_CW_APM_MODE_CONFIG;

import io.opentelemetry.contrib.awsxray.AwsXrayRemoteSampler;
import io.opentelemetry.sdk.autoconfigure.spi.AutoConfigurationCustomizer;
import io.opentelemetry.sdk.autoconfigure.spi.ConfigProperties;
import io.opentelemetry.sdk.autoconfigure.spi.internal.DefaultConfigProperties;
import io.opentelemetry.sdk.metrics.SdkMeterProviderBuilder;
import io.opentelemetry.sdk.metrics.export.MetricReader;
import io.opentelemetry.sdk.trace.SdkTracerProviderBuilder;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import software.amazon.opentelemetry.cloudwatch.spanmetrics.SpanMetricsProcessor;
import software.amazon.opentelemetry.cloudwatch.spanmetrics.internal.PluginTestState;
import software.amazon.opentelemetry.cloudwatch.spanmetrics.internal.SpanMetricsCustomizerProvider;

/** OTEL_AWS_CW_APM_MODE (v1 / dual / v2) in the Application Signals customizer. */
class AwsApplicationSignalsApmModeTest {

  private final AwsApplicationSignalsCustomizerProvider provider =
      new AwsApplicationSignalsCustomizerProvider();

  private final List<LogRecord> logs = new ArrayList<>();
  private final Handler handler =
      new Handler() {
        @Override
        public void publish(LogRecord record) {
          logs.add(record);
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}
      };

  @BeforeEach
  void setUp() {
    resetPluginState();
    Logger.getLogger(AwsApplicationSignalsCustomizerProvider.class.getName()).addHandler(handler);
    Logger.getLogger(CloudWatchApmMode.class.getName()).addHandler(handler);
  }

  @AfterEach
  void tearDown() {
    Logger.getLogger(AwsApplicationSignalsCustomizerProvider.class.getName())
        .removeHandler(handler);
    Logger.getLogger(CloudWatchApmMode.class.getName()).removeHandler(handler);
    resetPluginState();
  }

  private static void resetPluginState() {
    CloudWatchSpanMetricsWiring.resetForTesting();
    PluginTestState.reset();
  }

  // ---- Mode resolution ----

  @ParameterizedTest
  @ValueSource(strings = {"dual", "DUAL", "Dual", " dual "})
  void resolvesDualCaseInsensitively(String value) {
    assertThat(CloudWatchApmMode.resolve(config(mode(value)))).isEqualTo(CloudWatchApmMode.DUAL);
  }

  @ParameterizedTest
  @ValueSource(strings = {"v2", "V2"})
  void resolvesV2CaseInsensitively(String value) {
    assertThat(CloudWatchApmMode.resolve(config(mode(value)))).isEqualTo(CloudWatchApmMode.V2);
  }

  @ParameterizedTest
  @ValueSource(strings = {"v1", "V1", "", "  "})
  void resolvesV1(String value) {
    assertThat(CloudWatchApmMode.resolve(config(mode(value)))).isEqualTo(CloudWatchApmMode.V1);
  }

  @Test
  void unsetIsV1() {
    assertThat(CloudWatchApmMode.resolve(config(new HashMap<>()))).isEqualTo(CloudWatchApmMode.V1);
  }

  @Test
  void invalidValueWarnsAndBehavesAsV1() {
    Map<String, String> invalid = customize(appSignals(mode("v3")));

    assertThat(invalid).isEqualTo(customize(appSignals(new HashMap<>())));
    assertThat(messages(Level.WARNING))
        .anyMatch(m -> m.contains("Invalid OTEL_AWS_CW_APM_MODE") && m.contains("v3"));
  }

  @Test
  void logsResolvedModeOnceAtInfo() {
    customize(appSignals(mode("DUAL")));

    assertThat(messages(Level.INFO).stream().filter(m -> m.startsWith("CloudWatch APM mode")))
        .containsExactly("CloudWatch APM mode: dual");
  }

  // ---- v1: byte-for-byte today's behavior ----

  @Test
  void v1PropertiesAreUnchanged() {
    Map<String, String> unset = customize(appSignals(new HashMap<>()));

    assertThat(customize(appSignals(mode("v1")))).isEqualTo(unset);
    assertThat(unset)
        .containsEntry(OTEL_METRICS_EXPORTER, "none")
        .containsEntry("otel.logs.exporter", "none")
        .containsEntry(
            "otel.aws.application.signals.exporter.endpoint", "http://localhost:4316/v1/metrics")
        .containsEntry("otel.exporter.otlp.protocol", "http/protobuf")
        .containsEntry(OTEL_EXPORTER_OTLP_TRACES_ENDPOINT, "http://localhost:4316/v1/traces")
        .containsEntry("otel.traces.sampler", "xray")
        .containsEntry("otel.traces.sampler.arg", "endpoint=http://localhost:2000")
        .doesNotContainKeys(
            OTEL_EXPORTER_OTLP_METRICS_PROTOCOL, OTEL_EXPORTER_OTLP_METRICS_ENDPOINT);
  }

  @Test
  void v1RegistersNothingNew() {
    ConfigProperties config = effective(appSignals(mode("v1")));

    assertThat(provider.customizeSampler(Sampler.alwaysOn(), config))
        .isInstanceOf(AlwaysRecordSampler.class);
    assertThat(processorTypes(config))
        .containsExactly(AttributePropagatingSpanProcessor.class, AwsSpanMetricsProcessor.class);
    assertThat(readerCount(config)).isEqualTo(1);
    assertThat(CloudWatchSpanMetricsWiring.isClaimed()).isFalse();
    assertThat(PluginTestState.isHostManaged()).isFalse();
  }

  @Test
  void v1WithExplicitOtlpMetricsRegistersNoSpanMetrics() {
    // An OTLP metrics exporter alone does not turn span metrics on: only dual and v2 do.
    Map<String, String> props = appSignals(mode("v1"));
    props.put(OTEL_METRICS_EXPORTER, "otlp");
    ConfigProperties config = effective(props);

    provider.customizeSampler(Sampler.alwaysOn(), config);
    assertThat(processorTypes(config)).doesNotContain(SpanMetricsProcessor.class);
    assertThat(PluginTestState.isHostManaged()).isFalse();
  }

  // ---- dual ----

  @Test
  void dualDefaults() {
    Map<String, String> dual = customize(appSignals(mode("dual")));
    Map<String, String> v1 = customize(appSignals(new HashMap<>()));

    assertThat(dual)
        .containsEntry(OTEL_METRICS_EXPORTER, "otlp")
        .containsEntry(OTEL_EXPORTER_OTLP_METRICS_PROTOCOL, "http/protobuf")
        .containsEntry(OTEL_EXPORTER_OTLP_METRICS_ENDPOINT, "http://localhost:4318/v1/metrics");
    // Everything else is the v1 configuration.
    Map<String, String> dualRest = new HashMap<>(dual);
    dualRest.remove(OTEL_METRICS_EXPORTER);
    dualRest.remove(OTEL_EXPORTER_OTLP_METRICS_PROTOCOL);
    dualRest.remove(OTEL_EXPORTER_OTLP_METRICS_ENDPOINT);
    Map<String, String> v1Rest = new HashMap<>(v1);
    v1Rest.remove(OTEL_METRICS_EXPORTER);
    assertThat(dualRest).isEqualTo(v1Rest);
  }

  @Test
  void dualKeepsApplicationSignalsAndAddsSpanMetrics() {
    ConfigProperties config = effective(appSignals(mode("dual")));

    assertThat(provider.customizeSampler(Sampler.alwaysOn(), config))
        .isInstanceOf(AlwaysRecordSampler.class);
    assertThat(processorTypes(config))
        .containsExactly(
            AttributePropagatingSpanProcessor.class,
            SpanMetricsProcessor.class,
            AwsSpanMetricsProcessor.class);
    // The JMX runtime metrics reader to the Application Signals endpoint stays.
    assertThat(readerCount(config)).isEqualTo(1);
    assertThat(CloudWatchSpanMetricsWiring.isClaimed()).isTrue();
    assertThat(PluginTestState.isHostManaged()).isTrue();
  }

  @Test
  void dualWithExplicitNoneMetricsExporterDisablesSpanMetrics() {
    Map<String, String> props = appSignals(mode("dual"));
    props.put(OTEL_METRICS_EXPORTER, "none");
    ConfigProperties config = effective(props);

    provider.customizeSampler(Sampler.alwaysOn(), config);
    assertThat(processorTypes(config))
        .containsExactly(AttributePropagatingSpanProcessor.class, AwsSpanMetricsProcessor.class);
    // Still claimed, so a plugin jar loaded as an extension stays out too.
    assertThat(PluginTestState.isHostManaged()).isTrue();
    assertThat(messages(Level.WARNING))
        .anyMatch(m -> m.contains("OTEL_AWS_CW_APM_MODE=dual") && m.contains("none"));
  }

  // ---- v2 ----

  @Test
  void v2Defaults() {
    Map<String, String> v2 = customize(appSignals(mode("v2")));

    assertThat(v2)
        .containsEntry(OTEL_METRICS_EXPORTER, "otlp")
        .containsEntry(OTEL_EXPORTER_OTLP_METRICS_PROTOCOL, "http/protobuf")
        .containsEntry(OTEL_EXPORTER_OTLP_METRICS_ENDPOINT, "http://localhost:4318/v1/metrics")
        .containsEntry(OTEL_EXPORTER_OTLP_TRACES_ENDPOINT, "http://localhost:4318/v1/traces")
        .containsEntry("otel.traces.sampler", "xray")
        .containsEntry("otel.logs.exporter", "none")
        .doesNotContainKey("otel.aws.application.signals.exporter.endpoint");
  }

  @Test
  void v2DropsApplicationSignalsMetricsButKeepsSamplerAndSpanAttributes() {
    ConfigProperties config = effective(appSignals(mode("v2")));

    // 100% of spans still recorded for metrics, X-Ray sampler still the root.
    assertThat(provider.customizeSampler(Sampler.alwaysOn(), config))
        .isInstanceOf(AlwaysRecordSampler.class);
    assertThat(processorTypes(config))
        .containsExactly(AttributePropagatingSpanProcessor.class, SpanMetricsProcessor.class);
    // No ScopeBasedPeriodicMetricReader to the Application Signals endpoint.
    assertThat(readerCount(config)).isZero();
    // aws.* span attributes stay on exported spans.
    assertThat(provider.customizeSpanExporter(mock(SpanExporter.class), config))
        .isInstanceOf(AwsMetricAttributesSpanExporter.class);
  }

  // ---- Explicit customer values win ----

  @ParameterizedTest
  @ValueSource(strings = {"dual", "v2"})
  void explicitValuesWinOverModeDefaults(String apmMode) {
    Map<String, String> props = appSignals(mode(apmMode));
    props.put(OTEL_METRICS_EXPORTER, "otlp,console");
    props.put(OTEL_EXPORTER_OTLP_METRICS_PROTOCOL, "http/protobuf");
    props.put(OTEL_EXPORTER_OTLP_METRICS_ENDPOINT, "http://collector:4318/v1/metrics");
    props.put(OTEL_EXPORTER_OTLP_TRACES_ENDPOINT, "http://collector:4318/v1/traces");

    Map<String, String> result = provider.customizeProperties(config(props));

    assertThat(result)
        .doesNotContainKeys(
            OTEL_METRICS_EXPORTER,
            OTEL_EXPORTER_OTLP_METRICS_PROTOCOL,
            OTEL_EXPORTER_OTLP_METRICS_ENDPOINT,
            OTEL_EXPORTER_OTLP_TRACES_ENDPOINT);
  }

  @ParameterizedTest
  @ValueSource(strings = {"dual", "v2"})
  void genericOtlpEndpointCountsAsExplicit(String apmMode) {
    Map<String, String> props = appSignals(mode(apmMode));
    props.put("otel.exporter.otlp.endpoint", "http://collector:4318");

    Map<String, String> result = provider.customizeProperties(config(props));

    // Per the OTLP exporter spec the generic endpoint is the fallback for both signals, so
    // neither the span metrics nor the traces endpoint gets a local default (#1506).
    assertThat(result)
        .doesNotContainKeys(
            OTEL_EXPORTER_OTLP_METRICS_ENDPOINT, OTEL_EXPORTER_OTLP_TRACES_ENDPOINT);
  }

  @Test
  void emptyGenericOtlpEndpointIsTreatedAsUnset() {
    Map<String, String> props = appSignals(mode("v2"));
    props.put("otel.exporter.otlp.endpoint", "");

    assertThat(customize(props))
        .containsEntry(OTEL_EXPORTER_OTLP_METRICS_ENDPOINT, "http://localhost:4318/v1/metrics")
        .containsEntry(OTEL_EXPORTER_OTLP_TRACES_ENDPOINT, "http://localhost:4318/v1/traces");
  }

  @Test
  void grpcMetricsProtocolGetsNoHttpEndpointDefault() {
    Map<String, String> props = appSignals(mode("dual"));
    props.put(OTEL_EXPORTER_OTLP_METRICS_PROTOCOL, "grpc");

    assertThat(provider.customizeProperties(config(props)))
        .doesNotContainKeys(
            OTEL_EXPORTER_OTLP_METRICS_PROTOCOL, OTEL_EXPORTER_OTLP_METRICS_ENDPOINT);
  }

  // ---- Where the mode does not apply ----

  @ParameterizedTest
  @ValueSource(strings = {"dual", "v2"})
  void ignoredWithoutApplicationSignals(String apmMode) {
    Map<String, String> props = mode(apmMode);
    ConfigProperties config = config(props);

    Map<String, String> withMode = provider.customizeProperties(config);
    assertThat(withMode).isEqualTo(provider.customizeProperties(config(new HashMap<>())));

    SdkTracerProviderBuilder builder = mock(SdkTracerProviderBuilder.class);
    provider.customizeTracerProviderBuilder(builder, config);
    verify(builder, never()).addSpanProcessor(any());
    assertThat(provider.customizeSampler(Sampler.alwaysOn(), config))
        .isNotInstanceOf(AlwaysRecordSampler.class);
    assertThat(CloudWatchSpanMetricsWiring.isClaimed()).isFalse();
  }

  @ParameterizedTest
  @ValueSource(strings = {"dual", "v2"})
  void ignoredOnLambda(String apmMode) {
    Map<String, String> lambdaV1;
    Map<String, String> lambdaWithMode;
    try (MockedStatic<AwsApplicationSignalsCustomizerProvider> lambda =
        mockStatic(AwsApplicationSignalsCustomizerProvider.class, CALLS_REAL_METHODS)) {
      lambda.when(AwsApplicationSignalsCustomizerProvider::isLambdaEnvironment).thenReturn(true);
      lambda
          .when(AwsApplicationSignalsCustomizerProvider::hasCustomOtlpTracesEndpoint)
          .thenReturn(true);

      lambdaV1 = customize(appSignals(new HashMap<>()));
      lambdaWithMode = customize(appSignals(mode(apmMode)));

      ConfigProperties config = effective(appSignals(mode(apmMode)));
      provider.customizeSampler(Sampler.alwaysOn(), config);
      assertThat(processorTypes(config)).doesNotContain(SpanMetricsProcessor.class);
      assertThat(processorTypes(config)).contains(AwsSpanMetricsProcessor.class);
    }
    assertThat(lambdaWithMode).isEqualTo(lambdaV1);
    assertThat(CloudWatchSpanMetricsWiring.isClaimed()).isFalse();
    assertThat(messages(Level.INFO)).anyMatch(m -> m.contains("ignored on AWS Lambda"));
  }

  // ---- Bundled plugin plus the standalone plugin loaded as an extension ----

  @ParameterizedTest
  @ValueSource(strings = {"dual", "v2"})
  void extensionPluginCustomizerStandsDownWhenAdotOwnsTheWiring(String apmMode) {
    ConfigProperties config = effective(appSignals(mode(apmMode)));
    BiFunction<Sampler, ConfigProperties, Sampler> pluginSampler = pluginSamplerCustomizer();
    BiFunction<SdkTracerProviderBuilder, ConfigProperties, SdkTracerProviderBuilder> pluginTracer =
        pluginTracerProviderCustomizer();

    // Autoconfigure applies ADOT's customizers first, then the plugin's (ordered last).
    Sampler sampler = provider.customizeSampler(Sampler.alwaysOn(), config);
    assertThat(pluginSampler.apply(sampler, config)).isSameAs(sampler);

    SdkTracerProviderBuilder builder = mock(SdkTracerProviderBuilder.class);
    provider.customizeTracerProviderBuilder(builder, config);
    pluginTracer.apply(builder, config);
    ArgumentCaptor<SpanProcessor> processors = ArgumentCaptor.forClass(SpanProcessor.class);
    verify(builder, atLeastOnce()).addSpanProcessor(processors.capture());
    assertThat(processors.getAllValues().stream().filter(p -> p instanceof SpanMetricsProcessor))
        .hasSize(1);
  }

  @ParameterizedTest
  @ValueSource(strings = {"v1", "dual", "v2"})
  void wrapsXraySamplerAndKeepsItForAdaptiveSampling(String apmMode) {
    ConfigProperties config = effective(appSignals(mode(apmMode)));
    AwsXrayRemoteSampler xray = mock(AwsXrayRemoteSampler.class);

    assertThat(provider.customizeSampler(xray, config)).isInstanceOf(AlwaysRecordSampler.class);
    // The captured X-Ray sampler is what receives the exporter for adaptive sampling.
    provider.customizeSpanExporter(mock(SpanExporter.class), config);
    verify(xray).setSpanExporter(any());
  }

  @Test
  void doesNotRewrapItsOwnRecordForcingSampler() {
    Sampler wrapped = AlwaysRecordSampler.create(Sampler.alwaysOff());

    assertThat(provider.customizeSampler(wrapped, effective(appSignals(mode("dual")))))
        .isSameAs(wrapped);
  }

  @Test
  void doesNotRewrapTheCloudWatchPluginSampler() {
    Sampler plugin =
        software.amazon.opentelemetry.cloudwatch.spanmetrics.AlwaysRecordSampler.create(
            Sampler.alwaysOff());

    assertThat(provider.customizeSampler(plugin, effective(appSignals(mode("dual")))))
        .isSameAs(plugin);
  }

  // ---- Helpers ----

  @SuppressWarnings("unchecked")
  private static BiFunction<Sampler, ConfigProperties, Sampler> pluginSamplerCustomizer() {
    AutoConfigurationCustomizer customizer = mock(AutoConfigurationCustomizer.class);
    new SpanMetricsCustomizerProvider().customize(customizer);
    ArgumentCaptor<BiFunction<Sampler, ConfigProperties, Sampler>> captor =
        ArgumentCaptor.forClass(BiFunction.class);
    verify(customizer).addSamplerCustomizer(captor.capture());
    return captor.getValue();
  }

  @SuppressWarnings("unchecked")
  private static BiFunction<SdkTracerProviderBuilder, ConfigProperties, SdkTracerProviderBuilder>
      pluginTracerProviderCustomizer() {
    AutoConfigurationCustomizer customizer = mock(AutoConfigurationCustomizer.class);
    new SpanMetricsCustomizerProvider().customize(customizer);
    ArgumentCaptor<BiFunction<SdkTracerProviderBuilder, ConfigProperties, SdkTracerProviderBuilder>>
        captor = ArgumentCaptor.forClass(BiFunction.class);
    verify(customizer).addTracerProviderCustomizer(captor.capture());
    return captor.getValue();
  }

  private List<Class<?>> processorTypes(ConfigProperties config) {
    SdkTracerProviderBuilder builder = mock(SdkTracerProviderBuilder.class);
    provider.customizeTracerProviderBuilder(builder, config);
    ArgumentCaptor<SpanProcessor> processors = ArgumentCaptor.forClass(SpanProcessor.class);
    verify(builder, org.mockito.Mockito.atLeast(0)).addSpanProcessor(processors.capture());
    return processors.getAllValues().stream().map(Object::getClass).collect(Collectors.toList());
  }

  private int readerCount(ConfigProperties config) {
    SdkMeterProviderBuilder builder = mock(SdkMeterProviderBuilder.class);
    provider.customizeMeterProvider(builder, config);
    ArgumentCaptor<MetricReader> readers = ArgumentCaptor.forClass(MetricReader.class);
    verify(builder, org.mockito.Mockito.atLeast(0)).registerMetricReader(readers.capture());
    return readers.getAllValues().size();
  }

  private List<String> messages(Level level) {
    return logs.stream()
        .filter(r -> r.getLevel().equals(level))
        .map(
            r ->
                r.getParameters() == null
                    ? r.getMessage()
                    : java.text.MessageFormat.format(r.getMessage(), r.getParameters()))
        .collect(Collectors.toList());
  }

  /** The config the later customizers see: the input plus customizeProperties' defaults. */
  private ConfigProperties effective(Map<String, String> props) {
    Map<String, String> merged = new HashMap<>(props);
    merged.putAll(provider.customizeProperties(config(props)));
    return config(merged);
  }

  private Map<String, String> customize(Map<String, String> props) {
    return provider.customizeProperties(config(props));
  }

  private static Map<String, String> mode(String value) {
    Map<String, String> props = new HashMap<>();
    props.put(OTEL_AWS_CW_APM_MODE_CONFIG, value);
    return props;
  }

  private static Map<String, String> appSignals(Map<String, String> props) {
    Map<String, String> result = new HashMap<>(props);
    result.put(APPLICATION_SIGNALS_ENABLED_CONFIG, "true");
    return result;
  }

  private static ConfigProperties config(Map<String, String> props) {
    return DefaultConfigProperties.createFromMap(props);
  }
}
