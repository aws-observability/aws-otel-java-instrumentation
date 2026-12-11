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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.contrib.awsxray.AwsXrayAdaptiveSamplingConfig;
import io.opentelemetry.contrib.awsxray.AwsXrayRemoteSampler;
import io.opentelemetry.contrib.awsxray.ResourceHolder;
import io.opentelemetry.exporter.otlp.http.logs.OtlpHttpLogRecordExporter;
import io.opentelemetry.exporter.otlp.http.metrics.OtlpHttpMetricExporter;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.exporter.otlp.internal.OtlpConfigUtil;
import io.opentelemetry.exporter.otlp.metrics.OtlpGrpcMetricExporter;
import io.opentelemetry.exporter.otlp.trace.OtlpGrpcSpanExporter;
import io.opentelemetry.sdk.autoconfigure.spi.AutoConfigurationCustomizer;
import io.opentelemetry.sdk.autoconfigure.spi.AutoConfigurationCustomizerProvider;
import io.opentelemetry.sdk.autoconfigure.spi.ConfigProperties;
import io.opentelemetry.sdk.autoconfigure.spi.ConfigurationException;
import io.opentelemetry.sdk.logs.export.LogRecordExporter;
import io.opentelemetry.sdk.metrics.Aggregation;
import io.opentelemetry.sdk.metrics.InstrumentSelector;
import io.opentelemetry.sdk.metrics.InstrumentType;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.SdkMeterProviderBuilder;
import io.opentelemetry.sdk.metrics.View;
import io.opentelemetry.sdk.metrics.export.MetricExporter;
import io.opentelemetry.sdk.metrics.export.MetricReader;
import io.opentelemetry.sdk.metrics.export.PeriodicMetricReader;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProviderBuilder;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.annotation.concurrent.Immutable;
import software.amazon.opentelemetry.javaagent.providers.exporter.aws.logs.CompactConsoleLogRecordExporter;
import software.amazon.opentelemetry.javaagent.providers.exporter.otlp.aws.logs.OtlpAwsLogRecordExporterBuilder;
import software.amazon.opentelemetry.javaagent.providers.exporter.otlp.aws.metrics.OtlpAwsMetricExporterBuilder;
import software.amazon.opentelemetry.javaagent.providers.exporter.otlp.aws.traces.OtlpAwsSpanExporterBuilder;

/**
 * This customizer performs the following customizations:
 *
 * <ul>
 *   <li>Use AlwaysRecordSampler to record all spans.
 *   <li>Add SpanMetricsProcessor to create RED metrics.
 *   <li>Add AttributePropagatingSpanProcessor to propagate span attributes from parent to child
 *       spans.
 *   <li>Add AwsMetricAttributesSpanExporter to add more attributes to all spans.
 * </ul>
 *
 * <p>You can control when these customizations are applied using the property
 * otel.aws.application.signals.enabled or the environment variable
 * OTEL_AWS_APPLICATION_SIGNALS_ENABLED. This flag is disabled by default.
 *
 * <p>With Application Signals enabled (outside Lambda), {@code CLOUDWATCH_APM_MODE} ({@code
 * cloudwatch.apm.mode}) selects which metrics are emitted, see {@link CloudWatchApmMode}: {@code
 * v1} (default) is the behavior above; {@code dual} adds the bundled CloudWatch plugin span metrics
 * through the OTLP metrics exporter; {@code v2} emits only those span metrics and drops
 * AwsSpanMetricsProcessor and the Application Signals metrics exporter. All modes keep the
 * record-forcing sampler and AwsMetricAttributesSpanExporter.
 */
@Immutable
public final class AwsApplicationSignalsCustomizerProvider
    implements AutoConfigurationCustomizerProvider {
  // https://docs.aws.amazon.com/cli/v1/userguide/cli-configure-envvars.html
  static final String AWS_REGION = "aws.region";
  static final String AWS_DEFAULT_REGION = "aws.default.region";
  // TODO: We should clean up and get rid of using AWS_LAMBDA_FUNCTION_NAME and default to
  // upstream config property implementation.
  static final String AWS_LAMBDA_FUNCTION_NAME_CONFIG = "AWS_LAMBDA_FUNCTION_NAME";
  static final String AWS_LAMBDA_FUNCTION_NAME_PROP_CONFIG = "aws.lambda.function.name";
  static final String LAMBDA_APPLICATION_SIGNALS_REMOTE_ENVIRONMENT =
      "LAMBDA_APPLICATION_SIGNALS_REMOTE_ENVIRONMENT";

  private static final Duration DEFAULT_METRIC_EXPORT_INTERVAL = Duration.ofMinutes(1);
  private static final Logger logger =
      Logger.getLogger(AwsApplicationSignalsCustomizerProvider.class.getName());

  static final String OTLP_SIGV4_EXPORTER_SELECTED_LOG =
      "Using the CloudWatch OTLP metrics exporter; destination=CloudWatch Metrics OTLP endpoint; authentication=ADOT SigV4.";
  static final String OTLP_CONFIGURED_AUTH_EXPORTER_SELECTED_LOG =
      "Using the CloudWatch OTLP metrics exporter; destination=CloudWatch Metrics OTLP endpoint; authentication=signal-specific Authorization header; ADOT SigV4=disabled.";

  static final String AWS_OTLP_TRACES_ENDPOINT_PATTERN =
      "^https://xray\\.([a-z0-9-]+)\\.amazonaws\\.com(?:\\.cn)?/v1/traces$";

  static final String AWS_OTLP_LOGS_ENDPOINT_PATTERN =
      "^https://logs\\.([a-z0-9-]+)\\.amazonaws\\.com(?:\\.cn)?/v1/logs$";

  static final String AWS_OTLP_METRICS_ENDPOINT_PATTERN =
      "^https://monitoring\\.([a-z0-9-]+)\\.amazonaws\\.com(?:\\.cn)?/v1/metrics$";

  // https://docs.aws.amazon.com/AmazonCloudWatch/latest/monitoring/CloudWatch-OTLPEndpoint.html#CloudWatch-LogsEndpoint
  static final String AWS_OTLP_LOGS_GROUP_HEADER = "x-aws-log-group";
  static final String AWS_OTLP_LOGS_STREAM_HEADER = "x-aws-log-stream";
  static final String AWS_EMF_METRICS_NAMESPACE = "x-aws-metric-namespace";

  private static final String DEPRECATED_SMP_ENABLED_CONFIG = "otel.smp.enabled";
  private static final String DEPRECATED_APP_SIGNALS_ENABLED_CONFIG =
      "otel.aws.app.signals.enabled";
  static final String APPLICATION_SIGNALS_ENABLED_CONFIG = "otel.aws.application.signals.enabled";
  static final String PRESIGNED_URL_ATTRIBUTION_ENABLED_CONFIG =
      "otel.aws.application.signals.presigned-url-attribution.enabled";
  static final String OTEL_METRICS_ADD_APPLICATION_SIGNALS_DIMENSIONS =
      "otel.metrics.add.application.signals.dimensions";

  private static final String OTEL_RESOURCE_PROVIDERS_AWS_ENABLED =
      "otel.resource.providers.aws.enabled";
  private static final String APPLICATION_SIGNALS_RUNTIME_ENABLED_CONFIG =
      "otel.aws.application.signals.runtime.enabled";
  private static final String DEPRECATED_SMP_EXPORTER_ENDPOINT_CONFIG =
      "otel.aws.smp.exporter.endpoint";
  private static final String DEPRECATED_APP_SIGNALS_EXPORTER_ENDPOINT_CONFIG =
      "otel.aws.app.signals.exporter.endpoint";
  private static final String APPLICATION_SIGNALS_EXPORTER_ENDPOINT_CONFIG =
      "otel.aws.application.signals.exporter.endpoint";

  private static final String OTEL_JMX_TARGET_SYSTEM_CONFIG = "otel.jmx.target.system";
  private static final String OTEL_EXPORTER_OTLP_TRACES_ENDPOINT_CONFIG =
      "OTEL_EXPORTER_OTLP_TRACES_ENDPOINT";
  private static final String OTEL_EXPORTER_OTLP_ENDPOINT_CONFIG = "OTEL_EXPORTER_OTLP_ENDPOINT";
  static final String OTEL_EXPORTER_HTTP_PROTOBUF_PROTOCOL = "http/protobuf";

  private static final String AWS_XRAY_DAEMON_ADDRESS_CONFIG = "AWS_XRAY_DAEMON_ADDRESS";
  private static final String DEFAULT_UDP_ENDPOINT = "127.0.0.1:2000";
  private static final String OTEL_DISABLED_RESOURCE_PROVIDERS_CONFIG =
      "otel.java.disabled.resource.providers";
  private static final String OTEL_BSP_MAX_EXPORT_BATCH_SIZE_CONFIG =
      "otel.bsp.max.export.batch.size";

  static final String SYSTEM_OUT_LOG_RECORD_EXPORTER_NAME = "SystemOutLogRecordExporter";
  static final String OTEL_METRICS_EXPORTER = "otel.metrics.exporter";
  static final String OTEL_LOGS_EXPORTER = "otel.logs.exporter";
  static final String OTEL_TRACES_EXPORTER = "otel.traces.exporter";
  static final String OTEL_EXPORTER_OTLP_TRACES_PROTOCOL = "otel.exporter.otlp.traces.protocol";
  static final String OTEL_EXPORTER_OTLP_LOGS_PROTOCOL = "otel.exporter.otlp.logs.protocol";
  static final String OTEL_EXPORTER_OTLP_METRICS_PROTOCOL = "otel.exporter.otlp.metrics.protocol";
  private static final String OTEL_AWS_APPLICATION_SIGNALS_EXPORTER_ENDPOINT =
      "otel.aws.application.signals.exporter.endpoint";
  private static final String OTEL_EXPORTER_OTLP_PROTOCOL = "otel.exporter.otlp.protocol";
  static final String OTEL_EXPORTER_OTLP_ENDPOINT = "otel.exporter.otlp.endpoint";
  // CLOUDWATCH_APM_MODE=dual|v2 defaults: the CloudWatch agent's OTLP/HTTP receiver.
  static final String DEFAULT_SPAN_METRICS_ENDPOINT = "http://localhost:4318/v1/metrics";
  static final String DEFAULT_V2_TRACES_ENDPOINT = "http://localhost:4318/v1/traces";
  static final String OTEL_EXPORTER_OTLP_TRACES_ENDPOINT = "otel.exporter.otlp.traces.endpoint";
  static final String OTEL_EXPORTER_OTLP_LOGS_ENDPOINT = "otel.exporter.otlp.logs.endpoint";
  static final String OTEL_EXPORTER_OTLP_METRICS_ENDPOINT = "otel.exporter.otlp.metrics.endpoint";
  private static final String OTEL_TRACES_SAMPLER = "otel.traces.sampler";
  private static final String OTEL_TRACES_SAMPLER_ARG = "otel.traces.sampler.arg";
  static final String OTEL_EXPORTER_OTLP_LOGS_HEADERS = "otel.exporter.otlp.logs.headers";
  static final String OTEL_EXPORTER_OTLP_METRICS_HEADERS = "otel.exporter.otlp.metrics.headers";
  static final String OTEL_EXPORTER_OTLP_TRACES_HEADERS = "otel.exporter.otlp.traces.headers";
  static final String OTEL_EXPORTER_OTLP_HEADERS = "otel.exporter.otlp.headers";
  private static final String OTEL_EXPORTER_OTLP_COMPRESSION_CONFIG =
      "otel.exporter.otlp.compression";
  private static final String OTEL_EXPORTER_OTLP_TRACES_COMPRESSION_CONFIG =
      "otel.exporter.otlp.traces.compression";
  private static final String OTEL_EXPORTER_OTLP_LOGS_COMPRESSION_CONFIG =
      "otel.exporter.otlp.logs.compression";
  private static final String OTEL_EXPORTER_OTLP_METRICS_COMPRESSION_CONFIG =
      "otel.exporter.otlp.metrics.compression";

  private static final String AWS_XRAY_ADAPTIVE_SAMPLING_CONFIG =
      "aws.xray.adaptive.sampling.config";

  static final String CLOUDWATCH_PLUGIN_ALWAYS_RECORD_SAMPLER =
      "software.amazon.opentelemetry.cloudwatch.spanmetrics.AlwaysRecordSampler";

  // UDP packet can be upto 64KB. To limit the packet size, we limit the exported batch size.
  // This is a bit of a magic number, as there is no simple way to tell how many spans can make a
  // 64KB batch since spans can vary in size.
  private static final int LAMBDA_SPAN_EXPORT_BATCH_SIZE = 10;

  private Sampler sampler;

  public void customize(AutoConfigurationCustomizer autoConfiguration) {
    autoConfiguration.addPropertiesCustomizer(this::customizeProperties);
    autoConfiguration.addPropertiesCustomizer(this::customizeLambdaEnvProperties);
    autoConfiguration.addResourceCustomizer(this::customizeResource);
    autoConfiguration.addSamplerCustomizer(this::customizeSampler);
    autoConfiguration.addTracerProviderCustomizer(this::customizeTracerProviderBuilder);
    autoConfiguration.addMeterProviderCustomizer(this::customizeMeterProvider);
    autoConfiguration.addSpanExporterCustomizer(this::customizeSpanExporter);
    autoConfiguration.addLogRecordExporterCustomizer(this::customizeLogsExporter);
    autoConfiguration.addMetricExporterCustomizer(this::customizeMetricExporter);
  }

  static boolean shouldAddApplicationSignalsDimensionsEnabled(ConfigProperties props) {
    return props.getBoolean(OTEL_METRICS_ADD_APPLICATION_SIGNALS_DIMENSIONS, true);
  }

  private static AwsMetricAttributeGenerator createMetricAttributeGenerator(
      ConfigProperties configProps) {
    return new AwsMetricAttributeGenerator(
        configProps.getBoolean(PRESIGNED_URL_ATTRIBUTION_ENABLED_CONFIG, false));
  }

  static boolean isLambdaEnvironment(ConfigProperties props) {
    return props.getString(AWS_LAMBDA_FUNCTION_NAME_PROP_CONFIG) != null;
  }

  static boolean isLambdaEnvironment() {
    return System.getenv(AWS_LAMBDA_FUNCTION_NAME_CONFIG) != null;
  }

  static boolean hasCustomOtlpTracesEndpoint() {
    return hasCustomOtlpTracesEndpoint(System.getenv());
  }

  // Per the OTLP exporter spec, OTEL_EXPORTER_OTLP_ENDPOINT is the fallback when the
  // signal-specific OTEL_EXPORTER_OTLP_TRACES_ENDPOINT is not set, so either one counts as a
  // custom traces endpoint. Empty values are treated as unset.
  static boolean hasCustomOtlpTracesEndpoint(Map<String, String> env) {
    return isNonEmpty(env.get(OTEL_EXPORTER_OTLP_TRACES_ENDPOINT_CONFIG))
        || isNonEmpty(env.get(OTEL_EXPORTER_OTLP_ENDPOINT_CONFIG));
  }

  private static boolean isNonEmpty(String value) {
    return value != null && !value.isEmpty();
  }

  private boolean isApplicationSignalsEnabled(ConfigProperties configProps) {
    return configProps.getBoolean(
        APPLICATION_SIGNALS_ENABLED_CONFIG,
        configProps.getBoolean(
            DEPRECATED_APP_SIGNALS_ENABLED_CONFIG,
            configProps.getBoolean(DEPRECATED_SMP_ENABLED_CONFIG, false)));
  }

  private boolean isApplicationSignalsRuntimeEnabled(ConfigProperties configProps) {
    return isApplicationSignalsEnabled(configProps)
        && configProps.getBoolean(APPLICATION_SIGNALS_RUNTIME_ENABLED_CONFIG, true);
  }

  Map<String, String> customizeProperties(ConfigProperties configProps) {
    Map<String, String> propsOverride = new HashMap<>();
    boolean isLambdaEnvironment = isLambdaEnvironment();

    // Enable AWS Resource Providers
    propsOverride.put(OTEL_RESOURCE_PROVIDERS_AWS_ENABLED, "true");

    if (!isLambdaEnvironment) {
      propsOverride.put(
          OTEL_DISABLED_RESOURCE_PROVIDERS_CONFIG,
          this.disableResourceProvider(
              configProps,
              Collections.singletonList(
                  "io.opentelemetry.contrib.aws.resource.LambdaResourceProvider")));
    }

    if (isApplicationSignalsEnabled(configProps)) {
      CloudWatchApmMode apmMode = resolveAndLogApmMode(configProps, isLambdaEnvironment);
      if (!isLambdaEnvironment) {
        // Check if properties exist in `configProps`, and only set if missing
        if (apmMode.emitsSpanMetrics()) {
          putSpanMetricsExportDefaults(configProps, propsOverride);
        } else if (configProps.getString(OTEL_METRICS_EXPORTER) == null) {
          if (AwsApplicationSignalsConfigUtils.isAwsOtlpMetricsEndpoint(configProps)) {
            logger.warning(
                "CloudWatch OTLP metrics endpoint is configured, but the standard metrics exporter is disabled by the Application Signals default. Set OTEL_METRICS_EXPORTER=otlp to enable collector-less OTLP metrics export.");
          }
          propsOverride.put(OTEL_METRICS_EXPORTER, "none");
        }
        if (configProps.getString(OTEL_LOGS_EXPORTER) == null) {
          propsOverride.put(OTEL_LOGS_EXPORTER, "none");
        }
        if (apmMode.emitsApplicationSignalsMetrics()
            && configProps.getString(OTEL_AWS_APPLICATION_SIGNALS_EXPORTER_ENDPOINT) == null) {
          propsOverride.put(
              OTEL_AWS_APPLICATION_SIGNALS_EXPORTER_ENDPOINT, "http://localhost:4316/v1/metrics");
        }
        if (configProps.getString(OTEL_EXPORTER_OTLP_PROTOCOL) == null) {
          propsOverride.put(OTEL_EXPORTER_OTLP_PROTOCOL, "http/protobuf");
        }
        // Per the OTLP exporter spec, OTEL_EXPORTER_OTLP_ENDPOINT is the fallback when the
        // signal-specific traces endpoint is not set, so only default to the local agent when
        // neither is set. An empty generic endpoint is treated as unset. V2 sends traces to the
        // OTLP endpoint (:4318) instead of the Application Signals one.
        if (configProps.getString(OTEL_EXPORTER_OTLP_TRACES_ENDPOINT) == null
            && !isNonEmpty(configProps.getString(OTEL_EXPORTER_OTLP_ENDPOINT))) {
          propsOverride.put(
              OTEL_EXPORTER_OTLP_TRACES_ENDPOINT,
              apmMode == CloudWatchApmMode.V2
                  ? DEFAULT_V2_TRACES_ENDPOINT
                  : "http://localhost:4316/v1/traces");
        }
        if (configProps.getString(OTEL_TRACES_SAMPLER) == null) {
          propsOverride.put(OTEL_TRACES_SAMPLER, "xray");
        }
        if (configProps.getString(OTEL_TRACES_SAMPLER_ARG) == null) {
          propsOverride.put(OTEL_TRACES_SAMPLER_ARG, "endpoint=http://localhost:2000");
        }
      }

      if (isApplicationSignalsRuntimeEnabled(configProps)) {
        List<String> list = configProps.getList(OTEL_JMX_TARGET_SYSTEM_CONFIG);
        if (list.contains("jvm")) {
          logger.log(Level.INFO, "Found jmx in {0}", OTEL_JMX_TARGET_SYSTEM_CONFIG);
        } else {
          logger.log(Level.INFO, "Configure jmx in {0}", OTEL_JMX_TARGET_SYSTEM_CONFIG);
          List<String> jmxTargets = new ArrayList<>(list);
          jmxTargets.add("jvm");
          propsOverride.put(OTEL_JMX_TARGET_SYSTEM_CONFIG, String.join(",", jmxTargets));
        }
      }
    }

    // ADOT loads its own JMX rules for the target systems it ships (see AwsJmxRulesInstaller), the
    // other target systems are left to the upstream installer.
    String overriddenTargets = propsOverride.get(OTEL_JMX_TARGET_SYSTEM_CONFIG);
    List<String> jmxTargets =
        overriddenTargets != null
            ? Arrays.asList(overriddenTargets.split(","))
            : configProps.getList(OTEL_JMX_TARGET_SYSTEM_CONFIG);
    propsOverride.putAll(AwsJmxRulesInstaller.splitTargetSystems(jmxTargets));

    return propsOverride;
  }

  /**
   * Resolves {@code CLOUDWATCH_APM_MODE} with Application Signals enabled and logs the result once
   * per SDK build. On Lambda the mode is ignored (Lambda never emits Application Signals metrics
   * from the function) and {@link CloudWatchApmMode#V1} is returned.
   */
  private static CloudWatchApmMode resolveAndLogApmMode(
      ConfigProperties configProps, boolean isLambdaEnvironment) {
    if (isLambdaEnvironment) {
      if (CloudWatchApmMode.isSet(configProps)) {
        logger.log(
            Level.INFO,
            "CLOUDWATCH_APM_MODE is ignored on AWS Lambda; Lambda behavior is unchanged.");
      }
      return CloudWatchApmMode.V1;
    }
    CloudWatchApmMode mode = CloudWatchApmMode.resolveAndWarn(configProps);
    logger.log(Level.INFO, "CloudWatch APM mode: {0}", mode.configValue());
    return mode;
  }

  /**
   * Defaults for exporting the CloudWatch plugin span metrics through the OTLP metrics exporter
   * (dual and v2). Each one is only set when the customer left it, and its generic {@code
   * otel.exporter.otlp.*} fallback, unset.
   */
  private static void putSpanMetricsExportDefaults(
      ConfigProperties configProps, Map<String, String> propsOverride) {
    if (configProps.getString(OTEL_METRICS_EXPORTER) == null) {
      propsOverride.put(OTEL_METRICS_EXPORTER, "otlp");
    }
    String metricsProtocol =
        configProps.getString(
            OTEL_EXPORTER_OTLP_METRICS_PROTOCOL,
            configProps.getString(OTEL_EXPORTER_OTLP_PROTOCOL));
    if (metricsProtocol == null) {
      metricsProtocol = OTEL_EXPORTER_HTTP_PROTOBUF_PROTOCOL;
      propsOverride.put(OTEL_EXPORTER_OTLP_METRICS_PROTOCOL, metricsProtocol);
    }
    // The :4318 default is an OTLP/HTTP endpoint; with a customer-chosen gRPC protocol the
    // exporter's own default endpoint applies instead.
    if (OTEL_EXPORTER_HTTP_PROTOBUF_PROTOCOL.equals(metricsProtocol)
        && configProps.getString(OTEL_EXPORTER_OTLP_METRICS_ENDPOINT) == null
        && !isNonEmpty(configProps.getString(OTEL_EXPORTER_OTLP_ENDPOINT))) {
      propsOverride.put(OTEL_EXPORTER_OTLP_METRICS_ENDPOINT, DEFAULT_SPAN_METRICS_ENDPOINT);
    }
  }

  /**
   * The CLOUDWATCH_APM_MODE in effect: {@link CloudWatchApmMode#V1} unless Application Signals is
   * enabled outside Lambda.
   */
  private CloudWatchApmMode apmMode(ConfigProperties configProps) {
    if (!isApplicationSignalsEnabled(configProps) || isLambdaEnvironment()) {
      return CloudWatchApmMode.V1;
    }
    return CloudWatchApmMode.resolve(configProps);
  }

  /**
   * Whether ADOT registers the bundled CloudWatch plugin span metrics. Not under {@code
   * otel.metrics.exporter=none}: nothing would export them (Application Signals then drops every
   * instrument but its runtime metrics), and the processor's span marker would make downstream
   * span-metric generation skip those spans.
   */
  private boolean registersSpanMetrics(ConfigProperties configProps) {
    return apmMode(configProps).emitsSpanMetrics()
        && !configProps.getList(OTEL_METRICS_EXPORTER).contains("none");
  }

  private Map<String, String> customizeLambdaEnvProperties(ConfigProperties configProperties) {
    if (isLambdaEnvironment()) {
      Map<String, String> propsOverride = new HashMap<>(2);

      // Disable other AWS Resource Providers
      List<String> disabledResourceProviders =
          Arrays.asList(
              "io.opentelemetry.contrib.aws.resource.BeanstalkResourceProvider",
              "io.opentelemetry.contrib.aws.resource.Ec2ResourceProvider",
              "io.opentelemetry.contrib.aws.resource.EcsResourceProvider",
              "io.opentelemetry.contrib.aws.resource.EksResourceProvider");

      propsOverride.put(
          OTEL_DISABLED_RESOURCE_PROVIDERS_CONFIG,
          this.disableResourceProvider(configProperties, disabledResourceProviders));

      // Set the max export batch size for BatchSpanProcessors
      propsOverride.put(
          OTEL_BSP_MAX_EXPORT_BATCH_SIZE_CONFIG, String.valueOf(LAMBDA_SPAN_EXPORT_BATCH_SIZE));

      return propsOverride;
    }
    return Collections.emptyMap();
  }

  private String disableResourceProvider(
      ConfigProperties oldProps, List<String> resourceProviders) {
    List<String> list = oldProps.getList(OTEL_DISABLED_RESOURCE_PROVIDERS_CONFIG);
    Set<String> disabledResourceProviders = new HashSet<>(list);
    disabledResourceProviders.addAll(resourceProviders);
    return String.join(",", disabledResourceProviders);
  }

  private Resource customizeResource(Resource resource, ConfigProperties configProps) {
    if (isApplicationSignalsEnabled(configProps)) {
      AttributesBuilder builder = Attributes.builder();
      AwsResourceAttributeConfigurator.setServiceAttribute(
          resource,
          builder,
          () -> logger.log(Level.WARNING, "Service name is undefined, use UnknownService instead"));
      Resource additionalResource = Resource.create((builder.build()));
      return resource.merge(additionalResource);
    }
    return resource;
  }

  Sampler customizeSampler(Sampler sampler, ConfigProperties configProps) {
    if (sampler instanceof AwsXrayRemoteSampler) {
      String config = configProps.getString(AWS_XRAY_ADAPTIVE_SAMPLING_CONFIG);
      AwsXrayAdaptiveSamplingConfig parsedConfig = null;

      try {
        parsedConfig = parseConfigString(config);
      } catch (Exception e) {
        logger.log(
            Level.WARNING, "Failed to parse adaptive sampling configuration: {0}", e.getMessage());
      }

      if (parsedConfig != null) {
        try {
          ((AwsXrayRemoteSampler) sampler).setAdaptiveSamplingConfig(parsedConfig);
        } catch (Exception e) {
          logger.log(
              Level.WARNING, "Error processing adaptive sampling config: {0}", e.getMessage());
        }
      }
      this.sampler = sampler;
    } else if ("xray".equals(configProps.getString(OTEL_TRACES_SAMPLER))) {
      // Another customizer provider wrapped the X-Ray sampler before this one ran, so adaptive
      // sampling and the X-Ray sampler's span-metrics hooks cannot be wired up.
      logger.log(
          Level.WARNING,
          "Expected the AWS X-Ray remote sampler but got {0}; X-Ray adaptive sampling is disabled."
              + " A customizer provider that wraps the sampler must run after the ADOT customizers.",
          sampler.getDescription());
    }
    if (registersSpanMetrics(configProps)) {
      // Before the plugin's own customizer runs (it is ordered last), so a plugin jar also loaded
      // as an extension neither wraps the sampler nor adds a second span processor.
      CloudWatchSpanMetricsWiring.claim();
    }
    if (isApplicationSignalsEnabled(configProps) && !isRecordForcingSampler(sampler)) {
      return AlwaysRecordSampler.create(sampler);
    }
    return sampler;
  }

  // Samplers that already turn DROP into RECORD_ONLY. Wrapping them again only adds a call per
  // span.
  // The CloudWatch plugin's sampler is matched by name: ADOT does not depend on the plugin.
  static boolean isRecordForcingSampler(Sampler sampler) {
    return sampler instanceof AlwaysRecordSampler
        || CLOUDWATCH_PLUGIN_ALWAYS_RECORD_SAMPLER.equals(sampler.getClass().getName());
  }

  SdkTracerProviderBuilder customizeTracerProviderBuilder(
      SdkTracerProviderBuilder tracerProviderBuilder, ConfigProperties configProps) {
    if (isLambdaEnvironment()) {
      tracerProviderBuilder.addSpanProcessor(new AwsLambdaSpanProcessor());
    }

    if (isApplicationSignalsEnabled(configProps)) {
      logger.info("AWS Application Signals enabled");
      Duration exportInterval =
          SDKMeterProviderBuilder.getMetricExportInterval(
              configProps, DEFAULT_METRIC_EXPORT_INTERVAL, logger);
      // Construct and set local and remote attributes span processor
      tracerProviderBuilder.addSpanProcessor(
          AttributePropagatingSpanProcessorBuilder.create().build());

      // If running on Lambda, we just need to export 100% spans and skip generating any Application
      // Signals metrics.
      if (isLambdaEnvironment() && !hasCustomOtlpTracesEndpoint()) {
        String tracesEndpoint =
            Optional.ofNullable(System.getenv(AWS_XRAY_DAEMON_ADDRESS_CONFIG))
                .orElse(DEFAULT_UDP_ENDPOINT);
        SpanExporter spanExporter =
            new OtlpUdpSpanExporterBuilder()
                .setPayloadSampleDecision(TracePayloadSampleDecision.UNSAMPLED)
                .setEndpoint(tracesEndpoint)
                .build();

        // Wrap the udp exporter with the AwsMetricsAttributesSpanExporter to add Application
        // Signals attributes to unsampled spans too
        SpanExporter appSignalsSpanExporter =
            AwsMetricAttributesSpanExporterBuilder.create(
                    spanExporter, ResourceHolder.getResource())
                .setGenerator(createMetricAttributeGenerator(configProps))
                .build();

        tracerProviderBuilder.addSpanProcessor(
            AwsUnsampledOnlySpanProcessorBuilder.create()
                .setSpanExporter(appSignalsSpanExporter)
                .setMaxExportBatchSize(LAMBDA_SPAN_EXPORT_BATCH_SIZE)
                .build());
        return tracerProviderBuilder;
      }

      CloudWatchApmMode apmMode = apmMode(configProps);
      if (registersSpanMetrics(configProps)) {
        CloudWatchSpanMetricsWiring.addSpanMetricsProcessor(tracerProviderBuilder);
        logger.info(
            "CloudWatch plugin span metrics enabled (traces.span.metrics.*), exported by the OTLP"
                + " metrics exporter");
      } else if (apmMode.emitsSpanMetrics()) {
        logger.warning(
            "CLOUDWATCH_APM_MODE="
                + apmMode.configValue()
                + " but OTEL_METRICS_EXPORTER=none: span metrics are disabled. Unset"
                + " OTEL_METRICS_EXPORTER or set it to otlp.");
      }
      if (!apmMode.emitsApplicationSignalsMetrics()) {
        return tracerProviderBuilder;
      }

      // Construct meterProvider
      MetricExporter metricsExporter =
          ApplicationSignalsExporterProvider.INSTANCE.createExporter(configProps);

      MetricReader metricReader =
          PeriodicMetricReader.builder(metricsExporter).setInterval(exportInterval).build();

      SdkMeterProvider meterProvider =
          SdkMeterProvider.builder()
              .setResource(ResourceHolder.getResource())
              .registerMetricReader(metricReader)
              // Drop SDK internal telemetry metrics (e.g.
              // otel.sdk.metric_reader.collection.duration added in OTel SDK 1.60.0) to
              // avoid exporting them to the Application Signals endpoint.
              .registerView(
                  InstrumentSelector.builder().setMeterName("io.opentelemetry.sdk.metrics").build(),
                  View.builder().setAggregation(Aggregation.drop()).build())
              .build();

      // Construct and set application signals metrics processor
      AwsSpanMetricsProcessorBuilder awsSpanMetricsProcessorBuilder =
          AwsSpanMetricsProcessorBuilder.create(
              meterProvider, ResourceHolder.getResource(), meterProvider::forceFlush);
      awsSpanMetricsProcessorBuilder.setGenerator(createMetricAttributeGenerator(configProps));
      if (this.sampler != null) {
        awsSpanMetricsProcessorBuilder.setSampler(this.sampler);
      }
      SpanProcessor spanMetricsProcessor = awsSpanMetricsProcessorBuilder.build();
      tracerProviderBuilder.addSpanProcessor(spanMetricsProcessor);
    }
    return tracerProviderBuilder;
  }

  SdkMeterProviderBuilder customizeMeterProvider(
      SdkMeterProviderBuilder sdkMeterProviderBuilder, ConfigProperties configProps) {
    // V2 has no Application Signals metrics exporter: runtime metrics, when enabled, go through the
    // standard (OTLP) metrics exporter with everything else.
    if (isApplicationSignalsRuntimeEnabled(configProps)
        && apmMode(configProps).emitsApplicationSignalsMetrics()) {
      Set<String> registeredScopeNames = new HashSet<>(1);
      String jmxRuntimeScopeName = "io.opentelemetry.jmx";
      registeredScopeNames.add(jmxRuntimeScopeName);

      SDKMeterProviderBuilder.configureMetricFilter(
          configProps, sdkMeterProviderBuilder, registeredScopeNames, logger);

      MetricExporter metricsExporter =
          ApplicationSignalsExporterProvider.INSTANCE.createExporter(configProps);
      MetricReader metricReader =
          ScopeBasedPeriodicMetricReader.create(metricsExporter, registeredScopeNames)
              .setInterval(
                  SDKMeterProviderBuilder.getMetricExportInterval(
                      configProps, DEFAULT_METRIC_EXPORT_INTERVAL, logger))
              .build();
      sdkMeterProviderBuilder.registerMetricReader(metricReader);

      logger.info("AWS Application Signals runtime metric collection enabled");
    }
    return sdkMeterProviderBuilder;
  }

  SpanExporter customizeSpanExporter(SpanExporter spanExporter, ConfigProperties configProps) {
    // When running in Lambda, override the default OTLP exporter with UDP exporter
    if (isLambdaEnvironment()) {
      if (isOtlpSpanExporter(spanExporter) && !hasCustomOtlpTracesEndpoint()) {
        String tracesEndpoint =
            Optional.ofNullable(System.getenv(AWS_XRAY_DAEMON_ADDRESS_CONFIG))
                .orElse(DEFAULT_UDP_ENDPOINT);
        spanExporter =
            new OtlpUdpSpanExporterBuilder()
                .setPayloadSampleDecision(TracePayloadSampleDecision.SAMPLED)
                .setEndpoint(tracesEndpoint)
                .build();
      }
    }

    if (AwsApplicationSignalsConfigUtils.isSigV4EnabledTraces(configProps)
        && spanExporter instanceof OtlpHttpSpanExporter) {
      String compression =
          configProps.getString(
              OTEL_EXPORTER_OTLP_TRACES_COMPRESSION_CONFIG,
              configProps.getString(OTEL_EXPORTER_OTLP_COMPRESSION_CONFIG, "none"));

      try {
        spanExporter =
            OtlpAwsSpanExporterBuilder.create(
                    (OtlpHttpSpanExporter) spanExporter,
                    configProps.getString(OTEL_EXPORTER_OTLP_TRACES_ENDPOINT))
                .setCompression(compression)
                .build();
      } catch (Exception e) {
        // This technically should never happen as the validator checks for the correct env
        // variables
        throw new IllegalStateException(
            "Given SpanExporter is not an instance of OtlpHttpSpanExporter, please check that you have the correct environment variables: ",
            e);
      }
    }

    if (isApplicationSignalsEnabled(configProps)) {
      spanExporter =
          AwsMetricAttributesSpanExporterBuilder.create(spanExporter, ResourceHolder.getResource())
              .setGenerator(createMetricAttributeGenerator(configProps))
              .build();
    }

    if (this.sampler instanceof AwsXrayRemoteSampler) {
      ((AwsXrayRemoteSampler) this.sampler).setSpanExporter(spanExporter);
    }
    return spanExporter;
  }

  private boolean isOtlpSpanExporter(SpanExporter spanExporter) {
    return spanExporter instanceof OtlpGrpcSpanExporter
        || spanExporter instanceof OtlpHttpSpanExporter;
  }

  LogRecordExporter customizeLogsExporter(
      LogRecordExporter logsExporter, ConfigProperties configProps) {
    // Wrap OTLP exporter with SigV4 signing for AWS CloudWatch OTLP endpoint
    if (AwsApplicationSignalsConfigUtils.isSigV4EnabledLogs(configProps)
        && logsExporter instanceof OtlpHttpLogRecordExporter) {
      String compression =
          configProps.getString(
              OTEL_EXPORTER_OTLP_LOGS_COMPRESSION_CONFIG,
              configProps.getString(OTEL_EXPORTER_OTLP_COMPRESSION_CONFIG, "none"));

      return OtlpAwsLogRecordExporterBuilder.create(
              (OtlpHttpLogRecordExporter) logsExporter,
              configProps.getString(OTEL_EXPORTER_OTLP_LOGS_ENDPOINT))
          .setCompression(compression)
          .build();
    }

    if (isLambdaEnvironment(configProps)
        && logsExporter.getClass().getSimpleName().equals(SYSTEM_OUT_LOG_RECORD_EXPORTER_NAME)) {
      return new CompactConsoleLogRecordExporter();
    }

    return logsExporter;
  }

  MetricExporter customizeMetricExporter(
      MetricExporter metricExporter, ConfigProperties configProps) {

    if (metricExporter instanceof OtlpHttpMetricExporter
        && AwsApplicationSignalsConfigUtils.isSigV4EnabledMetrics(configProps)) {
      String compression =
          configProps.getString(
              OTEL_EXPORTER_OTLP_METRICS_COMPRESSION_CONFIG,
              configProps.getString(OTEL_EXPORTER_OTLP_COMPRESSION_CONFIG, "none"));
      logger.info(OTLP_SIGV4_EXPORTER_SELECTED_LOG);
      return OtlpAwsMetricExporterBuilder.create(
              (OtlpHttpMetricExporter) metricExporter,
              configProps.getString(OTEL_EXPORTER_OTLP_METRICS_ENDPOINT))
          .setCompression(compression)
          .build();
    }

    return metricExporter;
  }

  static AwsXrayAdaptiveSamplingConfig parseConfigString(String config)
      throws JsonProcessingException {
    if (config == null) {
      return null;
    }

    // Check if the config is a file path and the file exists
    Path path = Paths.get(config);
    if (Files.exists(path)) {
      try {
        config = String.join("\n", Files.readAllLines(path, StandardCharsets.UTF_8));
      } catch (IOException e) {
        throw new IllegalArgumentException(
            "Failed to read adaptive sampling configuration file: " + e.getMessage(), e);
      }
    }

    ObjectMapper yamlMapper = new ObjectMapper(new YAMLFactory());
    Map<String, Object> configMap =
        yamlMapper.readValue(config, new TypeReference<Map<String, Object>>() {});

    Object versionObj = configMap.get("version");
    if (versionObj == null) {
      throw new IllegalArgumentException(
          "Missing required 'version' field in adaptive sampling configuration");
    }

    double version = ((Number) versionObj).doubleValue();
    if (version >= 2L) {
      throw new IllegalArgumentException(
          "Incompatible adaptive sampling config version: "
              + version
              + ". This version of the AWS X-Ray remote sampler only supports versions strictly below 2.0.");
    }

    return yamlMapper.readValue(config, AwsXrayAdaptiveSamplingConfig.class);
  }

  private enum ApplicationSignalsExporterProvider {
    INSTANCE;

    public MetricExporter createExporter(ConfigProperties configProps) {
      String protocol =
          OtlpConfigUtil.getOtlpProtocol(OtlpConfigUtil.DATA_TYPE_METRICS, configProps);
      logger.log(
          Level.FINE, String.format("AWS Application Signals export protocol: %s", protocol));

      String applicationSignalsEndpoint;
      if (protocol.equals(OtlpConfigUtil.PROTOCOL_HTTP_PROTOBUF)) {
        applicationSignalsEndpoint =
            configProps.getString(
                APPLICATION_SIGNALS_EXPORTER_ENDPOINT_CONFIG,
                configProps.getString(
                    DEPRECATED_APP_SIGNALS_EXPORTER_ENDPOINT_CONFIG,
                    configProps.getString(
                        DEPRECATED_SMP_EXPORTER_ENDPOINT_CONFIG,
                        "http://localhost:4316/v1/metrics")));
        logger.log(
            Level.FINE,
            String.format(
                "AWS Application Signals export endpoint: %s", applicationSignalsEndpoint));
        return OtlpHttpMetricExporter.builder()
            .setEndpoint(applicationSignalsEndpoint)
            .setDefaultAggregationSelector(this::getAggregation)
            .setAggregationTemporalitySelector(CloudWatchTemporalitySelector.alwaysDelta())
            .build();
      } else if (protocol.equals(OtlpConfigUtil.PROTOCOL_GRPC)) {
        applicationSignalsEndpoint =
            configProps.getString(
                APPLICATION_SIGNALS_EXPORTER_ENDPOINT_CONFIG,
                configProps.getString(
                    DEPRECATED_APP_SIGNALS_EXPORTER_ENDPOINT_CONFIG,
                    configProps.getString(
                        DEPRECATED_SMP_EXPORTER_ENDPOINT_CONFIG, "http://localhost:4315")));
        logger.log(
            Level.FINE,
            String.format(
                "AWS Application Signals export endpoint: %s", applicationSignalsEndpoint));
        return OtlpGrpcMetricExporter.builder()
            .setEndpoint(applicationSignalsEndpoint)
            .setDefaultAggregationSelector(this::getAggregation)
            .setAggregationTemporalitySelector(CloudWatchTemporalitySelector.alwaysDelta())
            .build();
      }
      throw new ConfigurationException(
          "Unsupported AWS Application Signals export protocol: " + protocol);
    }

    private Aggregation getAggregation(InstrumentType instrumentType) {
      if (instrumentType == InstrumentType.HISTOGRAM) {
        return Aggregation.base2ExponentialBucketHistogram();
      }
      return Aggregation.defaultAggregation();
    }
  }
}
