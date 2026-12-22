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

import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar

plugins {
  java
  id("com.gradleup.shadow")
}

base {
  archivesBaseName = "aws-opentelemetry-agent-providers"
}

dependencies {
  // Dynamic Instrumentation bootstrap bridge (compileOnly: it is embedded in the agent JAR root by
  // the otelagent module and loaded via the bootstrap classloader at runtime).
  compileOnly(project(":di-bootstrap-bridge"))
  testImplementation(project(":di-bootstrap-bridge"))
  compileOnly("io.opentelemetry.javaagent:opentelemetry-javaagent-extension-api")
  compileOnly("io.opentelemetry.semconv:opentelemetry-semconv")
  compileOnly("io.opentelemetry.semconv:opentelemetry-semconv-incubating")
  testImplementation("io.opentelemetry.semconv:opentelemetry-semconv")
  testImplementation("io.opentelemetry.semconv:opentelemetry-semconv-incubating")
  compileOnly("com.google.errorprone:error_prone_annotations:2.19.1")
  compileOnly("io.opentelemetry:opentelemetry-sdk-extension-autoconfigure-spi")
  compileOnly("org.slf4j:slf4j-api")
  // JMX Metric Insight library and SDK autoconfigure, bundled in the agent, used to load the ADOT
  // JMX rules
  compileOnly("io.opentelemetry.instrumentation:opentelemetry-jmx-metrics")
  compileOnly("io.opentelemetry:opentelemetry-sdk-extension-autoconfigure")
  // byte-buddy-dep from the extension API conflicts with Mockito's byte-buddy
  testImplementation("io.opentelemetry.javaagent:opentelemetry-javaagent-extension-api") {
    exclude(group = "net.bytebuddy")
  }
  testImplementation("io.opentelemetry.instrumentation:opentelemetry-jmx-metrics")
  testImplementation(project(":instrumentation:jmx-metrics"))

  // CloudWatch plugin for OpenTelemetry (span metrics), wired by OTEL_AWS_CW_APM_MODE=dual|v2. Comes
  // from the included build (see settings.gradle.kts). compileOnly: the otelagent module bundles a
  // copy without the plugin's own SPI registrations, so ADOT owns the wiring.
  compileOnly("software.amazon.opentelemetry:cloudwatch-plugin-otel")
  testImplementation("software.amazon.opentelemetry:cloudwatch-plugin-otel")

  // Trace ID Generation and Sampling Rules
  implementation("io.opentelemetry.contrib:opentelemetry-aws-xray")
  // AWS Resource Detectors
  implementation("io.opentelemetry.contrib:opentelemetry-aws-resources")
  // JSON file reader
  implementation("com.fasterxml.jackson.core:jackson-databind:2.16.1")
  // YAML file reader
  implementation("com.fasterxml.jackson.dataformat:jackson-dataformat-yaml:2.16.1")
  // HTTP client for dynamic instrumentation configuration polling
  implementation("com.squareup.okhttp3:okhttp")
  // ASM for line-level instrumentation (relocated/shaded at build time)
  implementation("org.ow2.asm:asm:9.7")
  implementation("org.ow2.asm:asm-tree:9.7")
  // ARN parsing utilities
  implementation("software.amazon.awssdk:arns")
  // Export configuration
  compileOnly("io.opentelemetry:opentelemetry-exporter-otlp")
  // For Udp emitter
  compileOnly("io.opentelemetry:opentelemetry-exporter-otlp-common")

  // For OtlpAwsExporter SigV4 Authentication
  runtimeOnly("software.amazon.awssdk:sts")
  implementation("software.amazon.awssdk:auth")
  implementation("software.amazon.awssdk:http-auth-aws")
  implementation("software.amazon.awssdk:regions")
  // For EMF exporter
  implementation("software.amazon.awssdk:cloudwatchlogs")

  testImplementation("io.opentelemetry:opentelemetry-sdk-extension-autoconfigure")
  testImplementation("io.opentelemetry:opentelemetry-sdk-testing")
  testImplementation("io.opentelemetry.contrib:opentelemetry-aws-xray-propagator")
  testImplementation("io.opentelemetry:opentelemetry-extension-trace-propagators")
  testImplementation("com.google.guava:guava")
  testRuntimeOnly("io.opentelemetry:opentelemetry-exporter-otlp-common")
  testImplementation("io.opentelemetry:opentelemetry-exporter-otlp")
  testImplementation("io.opentelemetry.proto:opentelemetry-proto")

  compileOnly("com.google.code.findbugs:jsr305:3.0.2")
  testImplementation("org.mockito:mockito-core:5.14.2")
  testImplementation("org.mockito:mockito-junit-jupiter:5.14.2")
  testImplementation("software.amazon.awssdk:sts")
  testImplementation("software.amazon.awssdk:sso")
  testImplementation("software.amazon.awssdk:ssooidc")
}

tasks {
  // `new SecureRandom()` returns heap-stateful DRBG - not SnapStart-safe - when the JVM runs with
  // -Djava.security.egd=file:/dev/./urandom (note the /./), a common startup-tuning flag. Re-run the
  // ID generator tests under exactly that flag so a regression to the no-arg constructor fails here
  // instead of silently shipping colliding IDs to SnapStart functions.
  val snapStartEgdTest by registering(Test::class) {
    description = "Runs the SnapStart ID generator tests under -Djava.security.egd=file:/dev/./urandom"
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    systemProperty("java.security.egd", "file:/dev/./urandom")
    filter {
      includeTestsMatching("software.amazon.opentelemetry.javaagent.providers.SnapStartSafeAwsXrayIdGeneratorTest")
    }
  }

  named("check") {
    dependsOn(snapStartEgdTest)
  }

  val shadowJar by existing(ShadowJar::class) {
    archiveClassifier.set("")

    // We use io.opentelemetry.common for ComponentLoader, which discovers OTLP HTTP senders and
    // compressors. Match OTel's agent package names so our providers and its builders use the same
    // ComponentLoader type. OTel uses the same relocation:
    // https://github.com/open-telemetry/opentelemetry-java-instrumentation/blob/7b5713f7905abe16c80110c21992d7db998e7c35/conventions/src/main/kotlin/io.opentelemetry.instrumentation.javaagent-shadowing.gradle.kts#L44
    relocate("io.opentelemetry.common", "io.opentelemetry.javaagent.shaded.io.opentelemetry.common")

    // Relocate ASM to avoid conflicts with the application's ASM or ByteBuddy's internal ASM.
    relocate("org.objectweb.asm", "software.amazon.opentelemetry.javaagent.shaded.org.objectweb.asm")
  }
}
