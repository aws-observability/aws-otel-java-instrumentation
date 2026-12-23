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

package software.amazon.distro.opentelemetry.exporter.xray.udp.trace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static software.amazon.distro.opentelemetry.exporter.xray.udp.trace.UdpSpanPayload.MAX_UDP_DATAGRAM_SIZE;
import static software.amazon.distro.opentelemetry.exporter.xray.udp.trace.UdpSpanPayload.TRUNCATED_ATTRIBUTE_KEY;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.exporter.internal.marshal.Marshaler;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.SpanLimits;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class UdpSpanPayloadTest {

  private static final String PAYLOAD_PREFIX = "{\"format\": \"json\", \"version\": 1}\nT1S";
  private static final int MAX_SIZE =
      UdpSpanPayload.maxPayloadSize(PAYLOAD_PREFIX.getBytes(StandardCharsets.UTF_8).length);
  private static final Pattern SUFFIX =
      Pattern.compile("\\.\\.\\.\\[truncated: (\\d+) -> (\\d+) bytes]$");

  private final List<String> warnings = new ArrayList<>();
  private final Logger payloadLogger = Logger.getLogger(UdpSpanPayload.class.getName());
  private final Handler logHandler =
      new Handler() {
        @Override
        public void publish(LogRecord record) {
          if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
            warnings.add(record.getMessage());
          }
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}
      };

  @BeforeEach
  void addLogHandler() {
    payloadLogger.addHandler(logHandler);
  }

  @AfterEach
  void removeLogHandler() {
    payloadLogger.removeHandler(logHandler);
  }

  // --- maxPayloadSize ---

  @Test
  void largestPayloadFitsInDatagram() {
    assertThat(datagramSize(new byte[MAX_SIZE])).isLessThanOrEqualTo(MAX_UDP_DATAGRAM_SIZE);
    assertThat(datagramSize(new byte[MAX_SIZE + 3])).isGreaterThan(MAX_UDP_DATAGRAM_SIZE);
  }

  // --- buildPayloads ---

  @Test
  void smallBatchIsEncodedOnce() {
    List<SpanData> spans = makeSpans(repeatSizes(100, 10), new LinkedHashMap<>());
    AtomicInteger encodeCalls = new AtomicInteger();
    Function<List<SpanData>, Marshaler> encoder =
        batch -> {
          encodeCalls.incrementAndGet();
          return UdpSpanPayload.marshal(batch);
        };

    List<UdpSpanPayload.Payload> payloads = UdpSpanPayload.buildPayloads(spans, encoder, MAX_SIZE);

    assertThat(payloads).hasSize(1);
    assertThat(payloads.get(0).getSpanCount()).isEqualTo(10);
    assertThat(payloads.get(0).getData()).isEqualTo(UdpSpanPayload.encode(spans));
    assertThat(encodeCalls.get()).isEqualTo(1);
  }

  @Test
  void oversizedBatchIsSplitWithoutLosingSpans() {
    // Matches the reported case: 10 SQL spans of 6,000 characters encode to ~84KB
    List<SpanData> spans = makeSpans(repeatSizes(6_000, 10), new LinkedHashMap<>());
    assertThat(datagramSize(UdpSpanPayload.encode(spans))).isGreaterThan(MAX_UDP_DATAGRAM_SIZE);

    List<UdpSpanPayload.Payload> payloads =
        UdpSpanPayload.buildPayloads(spans, UdpSpanPayload::marshal, MAX_SIZE);

    assertThat(payloads.size()).isGreaterThan(1);
    assertThat(payloads.stream().mapToInt(UdpSpanPayload.Payload::getSpanCount).sum())
        .isEqualTo(10);
    List<io.opentelemetry.proto.trace.v1.Span> exported = new ArrayList<>();
    for (UdpSpanPayload.Payload payload : payloads) {
      assertThat(datagramSize(payload.getData())).isLessThanOrEqualTo(MAX_UDP_DATAGRAM_SIZE);
      exported.addAll(decodeSpans(payload.getData()));
    }
    assertThat(exported).hasSize(10);
    for (io.opentelemetry.proto.trace.v1.Span span : exported) {
      assertThat(attributes(span).get("db.statement").getStringValue()).hasSize(6_000);
      assertThat(attributes(span)).doesNotContainKey(TRUNCATED_ATTRIBUTE_KEY);
    }
  }

  @Test
  void onlyOversizedSpanIsTruncated() {
    List<SpanData> spans = makeSpans(Arrays.asList(100, 100_000, 100), new LinkedHashMap<>());

    List<UdpSpanPayload.Payload> payloads =
        UdpSpanPayload.buildPayloads(spans, UdpSpanPayload::marshal, MAX_SIZE);

    List<io.opentelemetry.proto.trace.v1.Span> exported = new ArrayList<>();
    for (UdpSpanPayload.Payload payload : payloads) {
      assertThat(datagramSize(payload.getData())).isLessThanOrEqualTo(MAX_UDP_DATAGRAM_SIZE);
      exported.addAll(decodeSpans(payload.getData()));
    }
    assertThat(exported).hasSize(3);
    List<String> truncated =
        exported.stream()
            .filter(span -> attributes(span).containsKey(TRUNCATED_ATTRIBUTE_KEY))
            .map(io.opentelemetry.proto.trace.v1.Span::getName)
            .collect(Collectors.toList());
    assertThat(truncated).containsExactly("INSERT 1");
  }

  // --- truncateSpan ---

  @Test
  void truncatesLongestValueAndKeepsOthers() {
    Map<String, Object> other = new LinkedHashMap<>();
    other.put("short", "keep me");
    other.put("medium", repeat("m", 1_000));
    other.put("count", 3L);
    SpanData span = makeSpans(Arrays.asList(100_000), other).get(0);

    byte[] data = truncate(span);

    assertThat(data).isNotNull();
    assertThat(datagramSize(data)).isLessThanOrEqualTo(MAX_UDP_DATAGRAM_SIZE);
    Map<String, AnyValue> attributes = attributes(decodeSpans(data).get(0));
    assertThat(markerPaths(attributes)).containsExactly("db.statement");
    int keptSize = assertSuffix(attributes.get("db.statement").getStringValue(), 100_000);
    assertThat(keptSize).isGreaterThan(MAX_SIZE - 2_000);
    assertThat(attributes.get("short").getStringValue()).isEqualTo("keep me");
    assertThat(attributes.get("medium").getStringValue()).isEqualTo(repeat("m", 1_000));
    assertThat(attributes.get("count").getIntValue()).isEqualTo(3);
    assertThat(warnings).anyMatch(message -> message.contains("Truncated db.statement"));
  }

  @Test
  void truncatesEventAttributes() {
    InMemorySpanExporter memoryExporter = InMemorySpanExporter.create();
    Tracer tracer = tracer(memoryExporter, SpanLimits.getDefault());
    Span failing = tracer.spanBuilder("failing").startSpan();
    failing.addEvent(
        "exception",
        Attributes.of(AttributeKey.stringKey("exception.stacktrace"), repeat("s", 100_000)));
    failing.end();

    byte[] data = truncate(memoryExporter.getFinishedSpanItems().get(0));

    assertThat(data).isNotNull();
    assertThat(datagramSize(data)).isLessThanOrEqualTo(MAX_UDP_DATAGRAM_SIZE);
    io.opentelemetry.proto.trace.v1.Span span = decodeSpans(data).get(0);
    assertThat(markerPaths(attributes(span))).containsExactly("events[0].exception.stacktrace");
    assertSuffix(
        toMap(span.getEvents(0).getAttributesList()).get("exception.stacktrace").getStringValue(),
        100_000);
  }

  @Test
  void truncatesLinkAttributes() {
    InMemorySpanExporter memoryExporter = InMemorySpanExporter.create();
    Tracer tracer = tracer(memoryExporter, SpanLimits.getDefault());
    SpanContext linked =
        SpanContext.create(
            "0af7651916cd43dd8448eb211c80319c",
            "b7ad6b7169203331",
            TraceFlags.getSampled(),
            TraceState.getDefault());
    tracer
        .spanBuilder("linked")
        .addLink(linked, Attributes.of(AttributeKey.stringKey("note"), repeat("n", 100_000)))
        .startSpan()
        .end();

    byte[] data = truncate(memoryExporter.getFinishedSpanItems().get(0));

    assertThat(data).isNotNull();
    assertThat(datagramSize(data)).isLessThanOrEqualTo(MAX_UDP_DATAGRAM_SIZE);
    io.opentelemetry.proto.trace.v1.Span span = decodeSpans(data).get(0);
    assertThat(markerPaths(attributes(span))).containsExactly("links[0].note");
    assertSuffix(toMap(span.getLinks(0).getAttributesList()).get("note").getStringValue(), 100_000);
  }

  @Test
  void truncatesStringArrays() {
    Map<String, Object> other = new LinkedHashMap<>();
    other.put("queries", Arrays.asList(repeat("q", 50_000), repeat("r", 50_000)));
    SpanData span = makeSpans(Arrays.asList(10), other).get(0);

    byte[] data = truncate(span);

    assertThat(data).isNotNull();
    assertThat(datagramSize(data)).isLessThanOrEqualTo(MAX_UDP_DATAGRAM_SIZE);
    Map<String, AnyValue> attributes = attributes(decodeSpans(data).get(0));
    assertThat(markerPaths(attributes)).containsExactlyInAnyOrder("queries[0]", "queries[1]");
    for (AnyValue item : attributes.get("queries").getArrayValue().getValuesList()) {
      assertSuffix(item.getStringValue(), 50_000);
    }
  }

  @Test
  void marksEveryTruncatedValue() {
    Map<String, Object> other = new LinkedHashMap<>();
    other.put("http.url", repeat("u", 60_000));
    other.put("short", "keep me");
    SpanData span = makeSpans(Arrays.asList(60_000), other).get(0);

    byte[] data = truncate(span);

    assertThat(data).isNotNull();
    assertThat(datagramSize(data)).isLessThanOrEqualTo(MAX_UDP_DATAGRAM_SIZE);
    Map<String, AnyValue> attributes = attributes(decodeSpans(data).get(0));
    assertThat(markerPaths(attributes)).containsExactlyInAnyOrder("db.statement", "http.url");
    assertSuffix(attributes.get("db.statement").getStringValue(), 60_000);
    assertSuffix(attributes.get("http.url").getStringValue(), 60_000);
    assertThat(attributes.get("short").getStringValue()).isEqualTo("keep me");
  }

  @Test
  void cutsOversizedValuesToACommonSize() {
    Map<String, Object> other = new LinkedHashMap<>();
    other.put("http.url", repeat("u", 40_000));
    other.put("stack", repeat("s", 50_000));
    other.put("small", repeat("x", 5_000));
    SpanData span = makeSpans(Arrays.asList(60_000), other).get(0);

    byte[] data = truncate(span);

    assertThat(data).isNotNull();
    assertThat(datagramSize(data)).isLessThanOrEqualTo(MAX_UDP_DATAGRAM_SIZE);
    Map<String, AnyValue> attributes = attributes(decodeSpans(data).get(0));
    assertThat(markerPaths(attributes))
        .containsExactlyInAnyOrder("db.statement", "http.url", "stack");
    List<Integer> keptSizes =
        Arrays.asList(
            assertSuffix(attributes.get("db.statement").getStringValue(), 60_000),
            assertSuffix(attributes.get("http.url").getStringValue(), 40_000),
            assertSuffix(attributes.get("stack").getStringValue(), 50_000));
    assertThat(new HashSet<>(keptSizes)).hasSize(1);
    // The common size is as large as fits: roughly the payload limit shared by the three values
    assertThat(keptSizes.get(0)).isGreaterThan((MAX_SIZE - 5_000) / 3 - 500);
    assertThat(attributes.get("small").getStringValue()).isEqualTo(repeat("x", 5_000));
  }

  @Test
  void cutsOnUtf8CharacterBoundary() {
    Map<String, Object> other = new LinkedHashMap<>();
    other.put("db.statement", repeat("中", 40_000));
    SpanData span = makeSpans(Arrays.asList(0), other).get(0);

    byte[] data = truncate(span);

    assertThat(data).isNotNull();
    String value = attributes(decodeSpans(data).get(0)).get("db.statement").getStringValue();
    int keptSize = assertSuffix(value, 120_000);
    String kept = value.substring(0, value.indexOf("...[truncated:"));
    assertThat(kept.chars().distinct().toArray()).containsExactly('中');
    assertThat(kept.getBytes(StandardCharsets.UTF_8)).hasSize(keptSize);
  }

  @Test
  void utf8TruncateNeverSplitsACharacter() {
    // "a" is 1 byte, "é" 2, "中" 3 and the emoji (a surrogate pair) 4 bytes in UTF-8
    String value = "aé中\uD83D\uDE00";
    assertThat(UdpSpanPayload.utf8Truncate(value, 1)).isEqualTo("a");
    assertThat(UdpSpanPayload.utf8Truncate(value, 2)).isEqualTo("a");
    assertThat(UdpSpanPayload.utf8Truncate(value, 3)).isEqualTo("aé");
    assertThat(UdpSpanPayload.utf8Truncate(value, 5)).isEqualTo("aé");
    assertThat(UdpSpanPayload.utf8Truncate(value, 6)).isEqualTo("aé中");
    assertThat(UdpSpanPayload.utf8Truncate(value, 9)).isEqualTo("aé中");
    assertThat(UdpSpanPayload.utf8Truncate(value, 10)).isEqualTo(value);
  }

  @Test
  void returnsNullWhenManySmallAttributesCannotFit() {
    SpanData span = makeSpans(Arrays.asList(0), manySmallAttributes()).get(0);

    assertThat(truncate(span)).isNull();
    assertThat(warnings).anyMatch(message -> message.contains("Dropping 1 span(s)"));
  }

  @Test
  void stopsEarlyWhenNothingIsLeftToCut() {
    SpanData span = makeSpans(Arrays.asList(0), manySmallAttributes()).get(0);
    AtomicInteger encodeCalls = new AtomicInteger();

    byte[] data =
        UdpSpanPayload.truncateSpan(
            span,
            batch -> {
              encodeCalls.incrementAndGet();
              return UdpSpanPayload.marshal(batch);
            },
            MAX_SIZE);

    assertThat(data).isNull();
    // One round that cuts nothing, then the final check
    assertThat(encodeCalls.get()).isEqualTo(2);
  }

  @Test
  void truncatesCopyWithoutTouchingOriginalSpan() {
    InMemorySpanExporter memoryExporter = InMemorySpanExporter.create();
    Tracer tracer = tracer(memoryExporter, SpanLimits.getDefault());
    Span huge = tracer.spanBuilder("huge").startSpan();
    huge.setAttribute("db.statement", repeat("y", 100_000));
    huge.setAttribute(
        AttributeKey.stringArrayKey("queries"), Arrays.asList(repeat("q", 30_000), "short"));
    huge.addEvent(
        "exception",
        Attributes.of(AttributeKey.stringKey("exception.stacktrace"), repeat("s", 50_000)));
    huge.end();
    SpanData span = memoryExporter.getFinishedSpanItems().get(0);

    byte[] data = truncate(span);

    assertThat(data).isNotNull();
    assertThat(datagramSize(data)).isLessThanOrEqualTo(MAX_UDP_DATAGRAM_SIZE);
    io.opentelemetry.proto.trace.v1.Span exported = decodeSpans(data).get(0);
    Map<String, AnyValue> attributes = attributes(exported);
    assertThat(markerPaths(attributes))
        .containsExactlyInAnyOrder("db.statement", "events[0].exception.stacktrace", "queries[0]");
    assertSuffix(attributes.get("db.statement").getStringValue(), 100_000);
    assertThat(attributes.get("queries").getArrayValue().getValues(1).getStringValue())
        .isEqualTo("short");
    assertSuffix(
        toMap(exported.getEvents(0).getAttributesList())
            .get("exception.stacktrace")
            .getStringValue(),
        50_000);
    // The marker attribute does not show up as a dropped attribute
    assertThat(exported.getDroppedAttributesCount()).isEqualTo(0);
    // The span itself is unchanged
    assertThat(span.getAttributes().get(AttributeKey.stringKey("db.statement")))
        .isEqualTo(repeat("y", 100_000));
    assertThat(
            span.getEvents()
                .get(0)
                .getAttributes()
                .get(AttributeKey.stringKey("exception.stacktrace")))
        .isEqualTo(repeat("s", 50_000));
    assertThat(span.getAttributes().get(AttributeKey.stringArrayKey(TRUNCATED_ATTRIBUTE_KEY)))
        .isNull();
  }

  // --- AwsXrayUdpSpanExporter ---

  @Test
  void exporterSendsOversizedBatchInMultipleDatagrams() {
    UdpSender sender = mock(UdpSender.class);
    AwsXrayUdpSpanExporter exporter = new AwsXrayUdpSpanExporterBuilder().setSender(sender).build();

    CompletableResultCode result =
        exporter.export(makeSpans(repeatSizes(6_000, 10), new LinkedHashMap<>()));

    assertThat(result.isSuccess()).isTrue();
    ArgumentCaptor<byte[]> captor = ArgumentCaptor.forClass(byte[].class);
    verify(sender, org.mockito.Mockito.atLeast(2)).send(captor.capture());
    int exported = 0;
    for (byte[] message : captor.getAllValues()) {
      assertThat(message.length).isLessThanOrEqualTo(MAX_UDP_DATAGRAM_SIZE);
      String text = new String(message, StandardCharsets.UTF_8);
      assertThat(text).startsWith(PAYLOAD_PREFIX);
      exported +=
          decodeSpans(Base64.getDecoder().decode(text.substring(PAYLOAD_PREFIX.length()))).size();
    }
    assertThat(exported).isEqualTo(10);
  }

  @Test
  void exporterSendFailureDoesNotStopRemainingDatagrams() {
    UdpSender sender = mock(UdpSender.class);
    doThrow(new UncheckedIOException(new IOException("boom")))
        .doNothing()
        .when(sender)
        .send(any(byte[].class));
    AwsXrayUdpSpanExporter exporter = new AwsXrayUdpSpanExporterBuilder().setSender(sender).build();

    CompletableResultCode result =
        exporter.export(makeSpans(repeatSizes(6_000, 10), new LinkedHashMap<>()));

    assertThat(result.isSuccess()).isFalse();
    verify(sender, org.mockito.Mockito.atLeast(2)).send(any(byte[].class));
  }

  @Test
  void exporterReportsFailureForUnfittableSpanAndSendsOthers() {
    UdpSender sender = mock(UdpSender.class);
    doNothing().when(sender).send(any(byte[].class));
    AwsXrayUdpSpanExporter exporter = new AwsXrayUdpSpanExporterBuilder().setSender(sender).build();
    List<SpanData> spans = new ArrayList<>(makeSpans(Arrays.asList(10), new LinkedHashMap<>()));
    spans.addAll(makeSpans(Arrays.asList(0), manySmallAttributes()));

    CompletableResultCode result = exporter.export(spans);

    assertThat(result.isSuccess()).isFalse();
    verify(sender, times(1)).send(any(byte[].class));
  }

  // --- Edge cases and Java specific behavior ---

  @Test
  void spanExactlyAtLimitIsSentUnchangedAndOneByteMoreIsTruncated() {
    int base = UdpSpanPayload.encode(makeSpans(Arrays.asList(0), new LinkedHashMap<>())).length;
    int length = MAX_SIZE - base;
    while (UdpSpanPayload.encode(makeSpans(Arrays.asList(length), new LinkedHashMap<>())).length
        > MAX_SIZE) {
      length--;
    }
    List<SpanData> atLimit = makeSpans(Arrays.asList(length), new LinkedHashMap<>());
    byte[] encoded = UdpSpanPayload.encode(atLimit);
    assertThat(encoded.length).isEqualTo(MAX_SIZE);
    assertThat(datagramSize(encoded)).isLessThanOrEqualTo(MAX_UDP_DATAGRAM_SIZE);

    List<UdpSpanPayload.Payload> payloads =
        UdpSpanPayload.buildPayloads(atLimit, UdpSpanPayload::marshal, MAX_SIZE);
    assertThat(payloads).hasSize(1);
    assertThat(payloads.get(0).getData()).isEqualTo(encoded);

    List<SpanData> overLimit = makeSpans(Arrays.asList(length + 1), new LinkedHashMap<>());
    payloads = UdpSpanPayload.buildPayloads(overLimit, UdpSpanPayload::marshal, MAX_SIZE);
    assertThat(payloads).hasSize(1);
    Map<String, AnyValue> attributes = attributes(decodeSpans(payloads.get(0).getData()).get(0));
    assertThat(markerPaths(attributes)).containsExactly("db.statement");
    assertThat(payloads.get(0).getData().length).isLessThanOrEqualTo(MAX_SIZE);
  }

  @Test
  void realSocketAcceptsLargestDatagramAndRejectsOneByteMore() throws Exception {
    try (Receiver receiver = new Receiver()) {
      UdpSender sender = new UdpSender("127.0.0.1", receiver.port());
      try {
        sender.send(new byte[MAX_UDP_DATAGRAM_SIZE]);
        assertThat(receiver.awaitDatagrams(1)).isTrue();
        assertThat(receiver.datagrams.get(0)).hasSize(MAX_UDP_DATAGRAM_SIZE);
        assertThatThrownBy(() -> sender.send(new byte[MAX_UDP_DATAGRAM_SIZE + 1]))
            .isInstanceOf(UncheckedIOException.class);
      } finally {
        sender.shutdown();
      }
    }
  }

  @Test
  void exporterDeliversEverySpanOverARealSocket() throws Exception {
    try (Receiver receiver = new Receiver()) {
      AwsXrayUdpSpanExporter exporter =
          new AwsXrayUdpSpanExporterBuilder().setEndpoint("127.0.0.1:" + receiver.port()).build();
      try {
        List<SpanData> spans = new ArrayList<>(makeSpans(repeatSizes(6_000, 10), new LinkedHashMap<>()));
        spans.addAll(makeSpans(Arrays.asList(120_000), new LinkedHashMap<>()));

        assertThat(exporter.export(spans).isSuccess()).isTrue();

        assertThat(receiver.awaitSpans(11)).isTrue();
        assertThat(receiver.truncatedSpanNames()).containsExactly("INSERT 0");
      } finally {
        exporter.shutdown();
      }
    }
  }

  @Test
  void emptyBatchSendsNothing() {
    UdpSender sender = mock(UdpSender.class);
    AwsXrayUdpSpanExporter exporter = new AwsXrayUdpSpanExporterBuilder().setSender(sender).build();

    assertThat(exporter.export(new ArrayList<>()).isSuccess()).isTrue();
    verify(sender, times(0)).send(any(byte[].class));
  }

  @Test
  void cutsSurrogatePairsWhole() {
    // Each emoji is 2 UTF-16 chars but 4 UTF-8 bytes; char length is not byte length
    String emoji = "\uD83D\uDE00";
    Map<String, Object> other = new LinkedHashMap<>();
    other.put("db.statement", "a" + repeat(emoji, 30_000));
    SpanData span = makeSpans(Arrays.asList(0), other).get(0);

    byte[] data = truncate(span);

    assertThat(data).isNotNull();
    assertThat(datagramSize(data)).isLessThanOrEqualTo(MAX_UDP_DATAGRAM_SIZE);
    String value = attributes(decodeSpans(data).get(0)).get("db.statement").getStringValue();
    int keptSize = assertSuffix(value, 1 + 4 * 30_000);
    String kept = value.substring(0, value.indexOf("...[truncated:"));
    assertThat(kept).startsWith("a");
    assertThat(kept.substring(1).replace(emoji, "")).isEmpty();
    assertThat((keptSize - 1) % 4).isEqualTo(0);
    assertThat(kept.length()).isEqualTo(1 + (keptSize - 1) / 2);
  }

  @Test
  void utf8TruncateAtEverySurrogatePairOffset() {
    String value = repeat("\uD83D\uDE00", 4);
    for (int maxBytes = 0; maxBytes <= 16; maxBytes++) {
      String kept = UdpSpanPayload.utf8Truncate(value, maxBytes);
      assertThat(kept.length() % 2).isEqualTo(0);
      assertThat(kept.getBytes(StandardCharsets.UTF_8).length).isEqualTo(maxBytes / 4 * 4);
      assertThat(Character.isHighSurrogate(kept.isEmpty() ? 'x' : kept.charAt(kept.length() - 1)))
          .isFalse();
    }
  }

  @Test
  void truncatesRecordedExceptionMessage() {
    InMemorySpanExporter memoryExporter = InMemorySpanExporter.create();
    Tracer tracer = tracer(memoryExporter, SpanLimits.getDefault());
    Span failing = tracer.spanBuilder("failing").startSpan();
    failing.recordException(new IllegalStateException(repeat("m", 100_000)));
    failing.end();

    byte[] data = truncate(memoryExporter.getFinishedSpanItems().get(0));

    assertThat(data).isNotNull();
    io.opentelemetry.proto.trace.v1.Span span = decodeSpans(data).get(0);
    assertThat(markerPaths(attributes(span))).contains("events[0].exception.message");
    Map<String, AnyValue> event = toMap(span.getEvents(0).getAttributesList());
    assertSuffix(event.get("exception.message").getStringValue(), 100_000);
    assertThat(event.get("exception.type").getStringValue())
        .isEqualTo(IllegalStateException.class.getName());
  }

  @Test
  void hugeSpanNameCannotBeTruncatedAndIsDropped() {
    InMemorySpanExporter memoryExporter = InMemorySpanExporter.create();
    tracer(memoryExporter, SpanLimits.getDefault())
        .spanBuilder(repeat("n", 100_000))
        .startSpan()
        .end();
    List<SpanData> spans = new ArrayList<>(makeSpans(Arrays.asList(10), new LinkedHashMap<>()));
    spans.addAll(memoryExporter.getFinishedSpanItems());

    List<UdpSpanPayload.Payload> payloads =
        UdpSpanPayload.buildPayloads(spans, UdpSpanPayload::marshal, MAX_SIZE);

    assertThat(payloads).hasSize(2);
    assertThat(decodeSpans(payloads.get(0).getData())).hasSize(1);
    assertThat(payloads.get(1).getData()).isNull();
    assertThat(warnings).anyMatch(message -> message.contains("Dropping 1 span(s)"));
  }

  @Test
  void hugeResourceAttributeIsNotTruncatedAndSpanIsDropped() {
    InMemorySpanExporter memoryExporter = InMemorySpanExporter.create();
    SdkTracerProvider.builder()
        .setResource(
            Resource.create(Attributes.of(AttributeKey.stringKey("big"), repeat("r", 70_000))))
        .addSpanProcessor(SimpleSpanProcessor.create(memoryExporter))
        .build()
        .get("test")
        .spanBuilder("span")
        .setAttribute("db.statement", repeat("x", 1_000))
        .startSpan()
        .end();

    assertThat(truncate(memoryExporter.getFinishedSpanItems().get(0))).isNull();
  }

  @Test
  void truncationFailureDropsOnlyThatSpan() {
    List<SpanData> spans = new ArrayList<>(makeSpans(Arrays.asList(10), new LinkedHashMap<>()));
    SpanData huge = makeSpans(Arrays.asList(100_000), new LinkedHashMap<>()).get(0);
    spans.add(huge);
    Function<List<SpanData>, Marshaler> encoder =
        batch -> {
          if (batch.size() == 1 && batch.get(0) != huge && batch.get(0) != spans.get(0)) {
            throw new IllegalStateException("boom");
          }
          return UdpSpanPayload.marshal(batch);
        };

    List<UdpSpanPayload.Payload> payloads = UdpSpanPayload.buildPayloads(spans, encoder, MAX_SIZE);

    assertThat(payloads).hasSize(2);
    assertThat(payloads.get(0).getData()).isNotNull();
    assertThat(payloads.get(1).getData()).isNull();
  }

  @Test
  void truncatedSpanKeepsEveryOtherField() {
    InMemorySpanExporter memoryExporter = InMemorySpanExporter.create();
    SpanLimits limits =
        SpanLimits.builder()
            .setMaxNumberOfAttributes(4)
            .setMaxNumberOfEvents(2)
            .setMaxNumberOfLinks(1)
            .setMaxNumberOfAttributesPerEvent(2)
            .setMaxNumberOfAttributesPerLink(2)
            .build();
    Tracer tracer =
        SdkTracerProvider.builder()
            .setSpanLimits(limits)
            .setResource(
                Resource.create(Attributes.of(AttributeKey.stringKey("service.name"), "s")))
            .addSpanProcessor(SimpleSpanProcessor.create(memoryExporter))
            .build()
            .get("scope-name", "1.2.3");
    SpanContext linked =
        SpanContext.create(
            "0af7651916cd43dd8448eb211c80319c",
            "b7ad6b7169203331",
            TraceFlags.getSampled(),
            TraceState.getDefault());
    Span span =
        tracer
            .spanBuilder("op")
            .setSpanKind(SpanKind.CLIENT)
            .addLink(
                linked,
                Attributes.of(
                    AttributeKey.stringKey("l1"),
                    repeat("l", 30_000),
                    AttributeKey.stringKey("l2"),
                    "a",
                    AttributeKey.stringKey("l3"),
                    "b"))
            .addLink(linked)
            .startSpan();
    span.setAttribute("db.statement", repeat("x", 80_000));
    for (int i = 0; i < 5; i++) {
      span.setAttribute("extra." + i, i);
    }
    span.addEvent("e0", Attributes.of(AttributeKey.stringKey("big"), repeat("e", 30_000)));
    span.addEvent("e1");
    span.addEvent("e2");
    span.setStatus(StatusCode.ERROR, "failed");
    span.end();
    SpanData original = memoryExporter.getFinishedSpanItems().get(0);
    assertThat(original.getTotalAttributeCount()).isGreaterThan(original.getAttributes().size());

    byte[] data = truncate(original);

    assertThat(data).isNotNull();
    ExportTraceServiceRequest truncatedRequest = parse(data);
    ExportTraceServiceRequest originalRequest = parse(UdpSpanPayload.encode(Collections.singletonList(original)));
    assertThat(truncatedRequest.getResourceSpans(0).getResource())
        .isEqualTo(originalRequest.getResourceSpans(0).getResource());
    assertThat(truncatedRequest.getResourceSpans(0).getScopeSpans(0).getScope())
        .isEqualTo(originalRequest.getResourceSpans(0).getScopeSpans(0).getScope());
    io.opentelemetry.proto.trace.v1.Span truncatedSpan = decodeSpans(data).get(0);
    io.opentelemetry.proto.trace.v1.Span originalSpan =
        decodeSpans(UdpSpanPayload.encode(Collections.singletonList(original))).get(0);
    assertThat(markerPaths(attributes(truncatedSpan)))
        .containsExactlyInAnyOrder("db.statement", "events[0].big", "links[0].l1");
    // Dropped attribute, event and link counts survive, and the marker is not counted as dropped
    assertThat(truncatedSpan.getDroppedAttributesCount())
        .isEqualTo(originalSpan.getDroppedAttributesCount())
        .isGreaterThan(0);
    assertThat(truncatedSpan.getDroppedEventsCount()).isEqualTo(1);
    assertThat(truncatedSpan.getDroppedLinksCount()).isEqualTo(1);
    assertThat(truncatedSpan.getLinks(0).getDroppedAttributesCount()).isEqualTo(1);
    // Apart from attribute values, the span is unchanged
    assertThat(withoutAttributes(truncatedSpan)).isEqualTo(withoutAttributes(originalSpan));
    // The original SpanData is untouched and a wrapper was exported
    assertThat(original.getAttributes().get(AttributeKey.stringKey("db.statement")))
        .hasSize(80_000);
    assertThat(original.getLinks().get(0).getAttributes().get(AttributeKey.stringKey("l1")))
        .hasSize(30_000);
  }

  @Test
  void concurrentExportsThroughBatchSpanProcessorShareOneSocket() throws Exception {
    try (Receiver receiver = new Receiver()) {
      // Records what is handed to the shared socket; the loopback receive buffer may drop bursts
      List<io.opentelemetry.proto.trace.v1.Span> sent = new CopyOnWriteArrayList<>();
      List<Throwable> sendErrors = new CopyOnWriteArrayList<>();
      UdpSender sender =
          new UdpSender("127.0.0.1", receiver.port()) {
            @Override
            public void send(byte[] data) {
              try {
                assertThat(data.length).isLessThanOrEqualTo(MAX_UDP_DATAGRAM_SIZE);
                super.send(data);
                String text = new String(data, StandardCharsets.UTF_8);
                sent.addAll(
                    decodeSpans(
                        Base64.getDecoder().decode(text.substring(PAYLOAD_PREFIX.length()))));
              } catch (Throwable t) {
                sendErrors.add(t);
                throw t;
              }
            }
          };
      AwsXrayUdpSpanExporter exporter = new AwsXrayUdpSpanExporterBuilder().setSender(sender).build();
      SdkTracerProvider provider =
          SdkTracerProvider.builder()
              .addSpanProcessor(
                  BatchSpanProcessor.builder(exporter).setMaxExportBatchSize(10).build())
              // A second processor exports from the calling threads, concurrently with the batch
              // one
              .addSpanProcessor(SimpleSpanProcessor.create(exporter))
              .build();
      Tracer tracer = provider.get("test");
      int threads = 4;
      int spansPerThread = 25;
      ExecutorService executor = Executors.newFixedThreadPool(threads);
      try {
        List<Future<?>> futures = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
          int thread = t;
          futures.add(
              executor.submit(
                  () -> {
                    for (int i = 0; i < spansPerThread; i++) {
                      Span span = tracer.spanBuilder("t" + thread + "-" + i).startSpan();
                      span.setAttribute("db.statement", repeat("x", i % 5 == 0 ? 70_000 : 6_000));
                      span.end();
                    }
                  }));
        }
        for (Future<?> future : futures) {
          future.get(30, TimeUnit.SECONDS);
        }
        assertThat(provider.forceFlush().join(30, TimeUnit.SECONDS).isSuccess()).isTrue();

        assertThat(sendErrors).isEmpty();
        // Every span is exported once by each processor, and only the 70KB ones are truncated
        assertThat(sent).hasSize(2 * threads * spansPerThread);
        assertThat(
                sent.stream()
                    .map(io.opentelemetry.proto.trace.v1.Span::getName)
                    .collect(Collectors.toSet()))
            .hasSize(threads * spansPerThread);
        assertThat(
                sent.stream().filter(span -> attributes(span).containsKey(TRUNCATED_ATTRIBUTE_KEY)))
            .hasSize(2 * threads * spansPerThread / 5);
        assertThat(receiver.datagrams).isNotEmpty();
      } finally {
        executor.shutdownNow();
        provider.shutdown().join(10, TimeUnit.SECONDS);
      }
    }
  }

  @Test
  void exportResultAlwaysCompletes() {
    UdpSender sender = mock(UdpSender.class);
    doThrow(new IllegalStateException("unexpected")).when(sender).send(any(byte[].class));
    AwsXrayUdpSpanExporter exporter = new AwsXrayUdpSpanExporterBuilder().setSender(sender).build();

    CompletableResultCode failedSend = exporter.export(makeSpans(Arrays.asList(10), new LinkedHashMap<>()));
    CompletableResultCode dropped =
        exporter.export(makeSpans(Arrays.asList(0), manySmallAttributes()));
    exporter.shutdown();
    CompletableResultCode afterShutdown = exporter.export(makeSpans(Arrays.asList(10), new LinkedHashMap<>()));

    for (CompletableResultCode result : Arrays.asList(failedSend, dropped, afterShutdown)) {
      assertThat(result.isDone()).isTrue();
      assertThat(result.isSuccess()).isFalse();
    }
  }

  private static ExportTraceServiceRequest parse(byte[] data) {
    try {
      return ExportTraceServiceRequest.parseFrom(data);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static io.opentelemetry.proto.trace.v1.Span withoutAttributes(
      io.opentelemetry.proto.trace.v1.Span span) {
    io.opentelemetry.proto.trace.v1.Span.Builder builder = span.toBuilder().clearAttributes();
    builder.getEventsBuilderList().forEach(event -> event.clearAttributes());
    builder.getLinksBuilderList().forEach(link -> link.clearAttributes());
    return builder.build();
  }

  /** A UDP listener on loopback that records datagrams and the spans in them. */
  private static final class Receiver implements AutoCloseable {
    private final DatagramSocket socket;
    private final Thread thread;
    final List<byte[]> datagrams = new CopyOnWriteArrayList<>();
    final List<io.opentelemetry.proto.trace.v1.Span> spans = new CopyOnWriteArrayList<>();

    Receiver() throws IOException {
      socket = new DatagramSocket(0, InetAddress.getLoopbackAddress());
      socket.setReceiveBufferSize(8 * 1024 * 1024);
      thread =
          new Thread(
              () -> {
                byte[] buffer = new byte[MAX_UDP_DATAGRAM_SIZE + 1];
                while (!socket.isClosed()) {
                  DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                  try {
                    socket.receive(packet);
                  } catch (IOException e) {
                    return;
                  }
                  byte[] data = Arrays.copyOf(packet.getData(), packet.getLength());
                  String text = new String(data, StandardCharsets.UTF_8);
                  if (text.startsWith(PAYLOAD_PREFIX.substring(0, PAYLOAD_PREFIX.length() - 3))) {
                    spans.addAll(
                        decodeSpans(
                            Base64.getDecoder().decode(text.substring(PAYLOAD_PREFIX.length()))));
                  }
                  datagrams.add(data);
                }
              });
      thread.setDaemon(true);
      thread.start();
    }

    int port() {
      return socket.getLocalPort();
    }

    boolean awaitDatagrams(int count) throws InterruptedException {
      return await(() -> datagrams.size() >= count);
    }

    boolean awaitSpans(int count) throws InterruptedException {
      boolean reached = await(() -> spans.size() >= count);
      return reached && spans.size() == count;
    }

    List<String> truncatedSpanNames() {
      return spans.stream()
          .filter(span -> attributes(span).containsKey(TRUNCATED_ATTRIBUTE_KEY))
          .map(io.opentelemetry.proto.trace.v1.Span::getName)
          .collect(Collectors.toList());
    }

    private static boolean await(java.util.function.BooleanSupplier condition)
        throws InterruptedException {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (System.nanoTime() < deadline) {
        if (condition.getAsBoolean()) {
          Thread.sleep(100);
          return true;
        }
        Thread.sleep(10);
      }
      return false;
    }

    @Override
    public void close() throws InterruptedException {
      socket.close();
      thread.join(5_000);
    }
  }

  // --- helpers ---

  private static String repeat(String value, int count) {
    StringBuilder builder = new StringBuilder(value.length() * count);
    for (int i = 0; i < count; i++) {
      builder.append(value);
    }
    return builder.toString();
  }

  private static byte[] truncate(SpanData span) {
    return UdpSpanPayload.truncateSpan(span, UdpSpanPayload::marshal, MAX_SIZE);
  }

  private static Tracer tracer(InMemorySpanExporter exporter, SpanLimits limits) {
    return SdkTracerProvider.builder()
        .setSpanLimits(limits)
        .addSpanProcessor(SimpleSpanProcessor.create(exporter))
        .build()
        .get("test");
  }

  private static List<SpanData> makeSpans(List<Integer> statementSizes, Map<String, Object> other) {
    InMemorySpanExporter memoryExporter = InMemorySpanExporter.create();
    Tracer tracer =
        tracer(memoryExporter, SpanLimits.builder().setMaxNumberOfAttributes(1_000).build());
    for (int i = 0; i < statementSizes.size(); i++) {
      Span span = tracer.spanBuilder("INSERT " + i).startSpan();
      span.setAttribute("db.statement", repeat("x", statementSizes.get(i)));
      for (Map.Entry<String, Object> entry : other.entrySet()) {
        Object value = entry.getValue();
        if (value instanceof String) {
          span.setAttribute(entry.getKey(), (String) value);
        } else if (value instanceof Long) {
          span.setAttribute(entry.getKey(), (Long) value);
        } else {
          @SuppressWarnings("unchecked")
          List<String> items = (List<String>) value;
          span.setAttribute(AttributeKey.stringArrayKey(entry.getKey()), items);
        }
      }
      span.end();
    }
    return memoryExporter.getFinishedSpanItems();
  }

  private static Map<String, Object> manySmallAttributes() {
    Map<String, Object> attributes = new LinkedHashMap<>();
    for (int i = 0; i < 500; i++) {
      attributes.put("key." + i, repeat("v", 200));
    }
    return attributes;
  }

  private static List<Integer> repeatSizes(int size, int count) {
    List<Integer> sizes = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      sizes.add(size);
    }
    return sizes;
  }

  private static List<io.opentelemetry.proto.trace.v1.Span> decodeSpans(byte[] data) {
    try {
      ExportTraceServiceRequest request = ExportTraceServiceRequest.parseFrom(data);
      List<io.opentelemetry.proto.trace.v1.Span> spans = new ArrayList<>();
      request
          .getResourceSpansList()
          .forEach(rs -> rs.getScopeSpansList().forEach(ss -> spans.addAll(ss.getSpansList())));
      return spans;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static Map<String, AnyValue> attributes(io.opentelemetry.proto.trace.v1.Span span) {
    return toMap(span.getAttributesList());
  }

  private static Map<String, AnyValue> toMap(List<KeyValue> keyValues) {
    Map<String, AnyValue> map = new LinkedHashMap<>();
    for (KeyValue keyValue : keyValues) {
      map.put(keyValue.getKey(), keyValue.getValue());
    }
    return map;
  }

  private static List<String> markerPaths(Map<String, AnyValue> attributes) {
    return attributes.get(TRUNCATED_ATTRIBUTE_KEY).getArrayValue().getValuesList().stream()
        .map(AnyValue::getStringValue)
        .collect(Collectors.toList());
  }

  /** Asserts value ends with the truncation suffix for originalSize and returns the kept size. */
  private static int assertSuffix(String value, int originalSize) {
    Matcher matcher = SUFFIX.matcher(value);
    assertThat(matcher.find()).as(value.substring(Math.max(0, value.length() - 80))).isTrue();
    assertThat(Integer.parseInt(matcher.group(1))).isEqualTo(originalSize);
    int keptSize = Integer.parseInt(matcher.group(2));
    assertThat(value.substring(0, matcher.start()).getBytes(StandardCharsets.UTF_8))
        .hasSize(keptSize);
    return keptSize;
  }

  private static int datagramSize(byte[] data) {
    return (PAYLOAD_PREFIX + Base64.getEncoder().encodeToString(data))
        .getBytes(StandardCharsets.UTF_8)
        .length;
  }
}
