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

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.AttributeType;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.exporter.internal.marshal.Marshaler;
import io.opentelemetry.exporter.internal.otlp.traces.TraceRequestMarshaler;
import io.opentelemetry.sdk.trace.data.DelegatingSpanData;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.LinkData;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.annotation.Nullable;

/**
 * Size-aware payload builder for exporting spans over UDP.
 *
 * <p>A UDP datagram cannot exceed 65,507 bytes. Spans are split into as many datagrams as needed,
 * and a single span that is still too large has its longest string attribute values truncated so it
 * fits. Truncated values and spans are marked so users can tell what was cut.
 */
final class UdpSpanPayload {

  private static final Logger logger = Logger.getLogger(UdpSpanPayload.class.getName());

  // Maximum UDP payload over IPv4: 65,535 - 8 byte UDP header - 20 byte IP header
  static final int MAX_UDP_DATAGRAM_SIZE = 65_507;

  static final String TRUNCATED_ATTRIBUTE_KEY = "aws.otel.udp.truncated";
  private static final AttributeKey<List<String>> TRUNCATED_ATTRIBUTE =
      AttributeKey.stringArrayKey(TRUNCATED_ATTRIBUTE_KEY);
  // Each truncated value keeps at least this many bytes so it stays readable
  static final int MIN_KEPT_VALUE_SIZE = 256;
  private static final int MAX_TRUNCATION_ROUNDS = 3;

  /** An encoded export request and the number of spans in it. */
  static final class Payload {
    private final int spanCount;
    @Nullable private final byte[] data;

    Payload(int spanCount, @Nullable byte[] data) {
      this.spanCount = spanCount;
      this.data = data;
    }

    int getSpanCount() {
      return spanCount;
    }

    /** The encoded payload, or null if the span could not be made to fit. */
    @Nullable
    byte[] getData() {
      return data;
    }
  }

  private UdpSpanPayload() {}

  /** Largest protobuf payload whose base64 encoding plus overhead fits in one datagram. */
  static int maxPayloadSize(int messageOverhead) {
    return (MAX_UDP_DATAGRAM_SIZE - messageOverhead) / 4 * 3;
  }

  /**
   * Prepares spans for encoding as a binary OTLP ExportTraceServiceRequest. The encoded size is
   * known before any bytes are written, so batches that do not fit are never serialized.
   */
  static Marshaler marshal(List<SpanData> spans) {
    return TraceRequestMarshaler.create(spans);
  }

  /** Encodes spans as a binary OTLP ExportTraceServiceRequest. */
  static byte[] encode(List<SpanData> spans) {
    return toByteArray(marshal(spans));
  }

  private static byte[] toByteArray(Marshaler marshaler) {
    ByteArrayOutputStream output = new ByteArrayOutputStream(marshaler.getBinarySerializedSize());
    try {
      marshaler.writeBinaryTo(output);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return output.toByteArray();
  }

  /**
   * Returns payloads that each fit within maxSize.
   *
   * <p>The common case encodes the batch once and returns it unchanged. Oversized batches are split
   * into chunks sized from the encoded length, so each span is re-encoded about once rather than
   * once per halving level; a chunk that is still too large is split again. A single oversized span
   * is truncated, see {@link #truncateSpan}. A payload's data is null if a span cannot be made to
   * fit.
   */
  static List<Payload> buildPayloads(
      List<SpanData> spans, Function<List<SpanData>, Marshaler> encoder, int maxSize) {
    List<Payload> payloads = new ArrayList<>();
    buildPayloads(spans, encoder, maxSize, payloads);
    return payloads;
  }

  private static void buildPayloads(
      List<SpanData> spans,
      Function<List<SpanData>, Marshaler> encoder,
      int maxSize,
      List<Payload> payloads) {
    Marshaler marshaler = encoder.apply(spans);
    int size = marshaler.getBinarySerializedSize();
    if (size <= maxSize) {
      payloads.add(new Payload(spans.size(), toByteArray(marshaler)));
      return;
    }
    if (spans.size() == 1) {
      byte[] truncated;
      try {
        truncated = truncateSpan(spans.get(0), encoder, maxSize);
      } catch (RuntimeException e) {
        // Only this span is lost; the rest of the batch is still sent
        logger.log(Level.WARNING, "Dropping 1 span(s): failed to truncate it to the UDP limit", e);
        truncated = null;
      }
      payloads.add(new Payload(1, truncated));
      return;
    }
    // Target 90% of the limit so chunks of unevenly sized spans usually fit on the first try
    long targetChunks = ceilDiv((long) size * 10, (long) maxSize * 9);
    int chunkCount = (int) Math.min(spans.size(), Math.max(2, targetChunks));
    int chunkSize = (int) ceilDiv(spans.size(), chunkCount);
    for (int start = 0; start < spans.size(); start += chunkSize) {
      buildPayloads(
          spans.subList(start, Math.min(start + chunkSize, spans.size())),
          encoder,
          maxSize,
          payloads);
    }
  }

  /**
   * Encodes a copy of span with its longest string values cut down to a common size until it fits
   * in maxSize.
   *
   * <p>Span, event and link attributes are truncated, including string array items; resource and
   * scope attributes are left as is. Each truncated value ends with a suffix giving its original
   * and kept size, and the span gets a {@value #TRUNCATED_ATTRIBUTE_KEY} attribute listing the
   * truncated paths. The original span is not modified.
   *
   * @return the encoded payload, or null if it still does not fit
   */
  @Nullable
  static byte[] truncateSpan(
      SpanData span, Function<List<SpanData>, Marshaler> encoder, int maxSize) {
    TruncatableSpan truncatable = new TruncatableSpan(span);
    // attribute path -> original value, in truncation order
    Map<String, String> originals = new LinkedHashMap<>();

    for (int round = 0; round < MAX_TRUNCATION_ROUNDS; round++) {
      Marshaler marshaler = encoder.apply(Collections.singletonList(truncatable.toSpanData()));
      long need = (long) marshaler.getBinarySerializedSize() - maxSize;
      if (need <= 0) {
        logTruncated(originals);
        return toByteArray(marshaler);
      }
      if (originals.isEmpty()) {
        // The first truncation adds the marker attribute key
        need += TRUNCATED_ATTRIBUTE_KEY.length() + 8;
      }
      List<StringSlot> candidates = truncatable.stringValues();
      long[] sizes = new long[candidates.size()];
      long[] overheads = new long[candidates.size()];
      for (int i = 0; i < candidates.size(); i++) {
        StringSlot candidate = candidates.get(i);
        String original = originals.getOrDefault(candidate.path, candidate.get());
        // Kept size is unknown until the value is cut, so reserve room for the longest suffix
        int originalSize = utf8Length(original);
        long overhead = truncationSuffix(originalSize, originalSize).length();
        if (!originals.containsKey(candidate.path)) {
          // A newly truncated path also grows the marker attribute listing it
          overhead += utf8Length(candidate.path) + 8;
        }
        sizes[i] = utf8Length(candidate.get());
        overheads[i] = overhead;
      }
      int keep = uniformKeepSize(sizes, overheads, need);
      boolean changed = false;
      for (StringSlot candidate : candidates) {
        changed |= truncateValue(candidate, keep, originals);
      }
      if (!changed) {
        // Nothing left to cut, so further rounds would not change the span either
        break;
      }
      truncatable.setTruncatedPaths(new ArrayList<>(originals.keySet()));
    }

    Marshaler marshaler = encoder.apply(Collections.singletonList(truncatable.toSpanData()));
    int size = marshaler.getBinarySerializedSize();
    if (size <= maxSize) {
      logTruncated(originals);
      return toByteArray(marshaler);
    }
    logger.log(
        Level.WARNING,
        String.format("Dropping 1 span(s): %d bytes after truncation exceeds the UDP limit", size));
    return null;
  }

  /**
   * Largest size that saves at least need bytes when every longer value is cut down to it.
   *
   * <p>Cutting all oversized values to one common size keeps as much of each value as possible,
   * instead of emptying the longest value while leaving the next longest untouched.
   */
  // Visible for testing
  static int uniformKeepSize(long[] sizes, long[] overheads, long need) {
    int low = MIN_KEPT_VALUE_SIZE;
    long maxSize = low;
    for (long size : sizes) {
      maxSize = Math.max(maxSize, size);
    }
    int high = (int) maxSize;
    if (saved(sizes, overheads, low) < need) {
      return low;
    }
    while (low < high) {
      int mid = (int) (((long) low + high + 1) / 2);
      if (saved(sizes, overheads, mid) >= need) {
        low = mid;
      } else {
        high = mid - 1;
      }
    }
    return low;
  }

  private static long saved(long[] sizes, long[] overheads, int keep) {
    long saved = 0;
    for (int i = 0; i < sizes.length; i++) {
      if (sizes[i] > keep + overheads[i]) {
        saved += sizes[i] - keep - overheads[i];
      }
    }
    return saved;
  }

  /**
   * Cuts a value down to keep bytes plus the truncation suffix, if it is longer than that.
   *
   * @return whether the value was cut
   */
  private static boolean truncateValue(StringSlot slot, int keep, Map<String, String> originals) {
    String current = slot.get();
    String original = originals.getOrDefault(slot.path, current);
    int originalSize = utf8Length(original);
    if (utf8Length(current) <= keep + truncationSuffix(originalSize, originalSize).length()) {
      return false;
    }
    String kept = utf8Truncate(original, keep);
    slot.set(kept + truncationSuffix(originalSize, utf8Length(kept)));
    originals.put(slot.path, original);
    return true;
  }

  static String truncationSuffix(int originalSize, int keptSize) {
    return "...[truncated: " + originalSize + " -> " + keptSize + " bytes]";
  }

  private static void logTruncated(Map<String, String> originals) {
    logger.log(
        Level.WARNING,
        String.format(
            "Truncated %s to fit the %d byte UDP limit",
            String.join(", ", originals.keySet()), MAX_UDP_DATAGRAM_SIZE));
  }

  private static int utf8Length(String value) {
    return value.getBytes(StandardCharsets.UTF_8).length;
  }

  /** Returns the longest prefix of value that is at most maxBytes in UTF-8, on a char boundary. */
  // Visible for testing
  static String utf8Truncate(String value, int maxBytes) {
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    if (bytes.length <= maxBytes) {
      return value;
    }
    int end = maxBytes;
    // Drop a multi-byte character cut in half at the end: back up over its continuation bytes
    while (end > 0 && (bytes[end] & 0xC0) == 0x80) {
      end--;
    }
    return new String(bytes, 0, end, StandardCharsets.UTF_8);
  }

  private static long ceilDiv(long dividend, long divisor) {
    return (dividend + divisor - 1) / divisor;
  }

  /** A mutable copy of an attribute set, rebuilt into {@link Attributes} only when changed. */
  private static final class MutableAttributes {
    private final Attributes original;
    private final Map<AttributeKey<?>, Object> values;
    private boolean changed;

    MutableAttributes(Attributes original) {
      this.original = original;
      this.values = new LinkedHashMap<>(original.asMap());
    }

    Attributes toAttributes() {
      if (!changed) {
        return original;
      }
      AttributesBuilder builder = Attributes.builder();
      values.forEach((key, value) -> putUnchecked(builder, key, value));
      return builder.build();
    }

    @SuppressWarnings("unchecked")
    private static <T> void putUnchecked(AttributesBuilder builder, AttributeKey<T> key, Object v) {
      builder.put(key, (T) v);
    }

    void collect(String prefix, List<StringSlot> slots) {
      for (Map.Entry<AttributeKey<?>, Object> entry : values.entrySet()) {
        AttributeKey<?> key = entry.getKey();
        if (key.getKey().equals(TRUNCATED_ATTRIBUTE_KEY)) {
          continue;
        }
        if (key.getType() == AttributeType.STRING) {
          slots.add(new StringSlot(this, key, -1, prefix + key.getKey()));
        } else if (key.getType() == AttributeType.STRING_ARRAY) {
          List<?> items = (List<?>) entry.getValue();
          for (int i = 0; i < items.size(); i++) {
            slots.add(new StringSlot(this, key, i, prefix + key.getKey() + "[" + i + "]"));
          }
        }
      }
    }
  }

  /** A string attribute value, optionally an item of a string array value. */
  private static final class StringSlot {
    private final MutableAttributes attributes;
    private final AttributeKey<?> key;
    private final int index;
    final String path;

    StringSlot(MutableAttributes attributes, AttributeKey<?> key, int index, String path) {
      this.attributes = attributes;
      this.key = key;
      this.index = index;
      this.path = path;
    }

    String get() {
      Object value = attributes.values.get(key);
      return index < 0 ? (String) value : (String) ((List<?>) value).get(index);
    }

    void set(String newValue) {
      if (index < 0) {
        attributes.values.put(key, newValue);
      } else {
        List<Object> items = new ArrayList<>((List<?>) attributes.values.get(key));
        items.set(index, newValue);
        attributes.values.put(key, Collections.unmodifiableList(items));
      }
      attributes.changed = true;
    }
  }

  /** Working copy of a span's span, event and link attributes, used to build truncated copies. */
  private static final class TruncatableSpan {
    private final SpanData span;
    private final MutableAttributes attributes;
    private final List<MutableAttributes> eventAttributes = new ArrayList<>();
    private final List<MutableAttributes> linkAttributes = new ArrayList<>();
    @Nullable private List<String> truncatedPaths;

    TruncatableSpan(SpanData span) {
      this.span = span;
      this.attributes = new MutableAttributes(span.getAttributes());
      for (EventData event : span.getEvents()) {
        eventAttributes.add(new MutableAttributes(event.getAttributes()));
      }
      for (LinkData link : span.getLinks()) {
        linkAttributes.add(new MutableAttributes(link.getAttributes()));
      }
    }

    List<StringSlot> stringValues() {
      List<StringSlot> slots = new ArrayList<>();
      attributes.collect("", slots);
      for (int i = 0; i < eventAttributes.size(); i++) {
        eventAttributes.get(i).collect("events[" + i + "].", slots);
      }
      for (int i = 0; i < linkAttributes.size(); i++) {
        linkAttributes.get(i).collect("links[" + i + "].", slots);
      }
      return slots;
    }

    void setTruncatedPaths(List<String> paths) {
      this.truncatedPaths = Collections.unmodifiableList(paths);
    }

    SpanData toSpanData() {
      Attributes spanAttributes = attributes.toAttributes();
      int totalAttributeCount = span.getTotalAttributeCount();
      if (truncatedPaths != null) {
        // Count the marker so the encoded dropped attribute count stays unchanged
        if (spanAttributes.get(TRUNCATED_ATTRIBUTE) == null) {
          totalAttributeCount++;
        }
        spanAttributes =
            spanAttributes.toBuilder().put(TRUNCATED_ATTRIBUTE, truncatedPaths).build();
      }
      List<EventData> events = span.getEvents();
      List<EventData> newEvents = new ArrayList<>(events.size());
      for (int i = 0; i < events.size(); i++) {
        EventData event = events.get(i);
        MutableAttributes mutable = eventAttributes.get(i);
        newEvents.add(
            mutable.changed
                ? EventData.create(
                    event.getEpochNanos(),
                    event.getName(),
                    mutable.toAttributes(),
                    event.getTotalAttributeCount())
                : event);
      }
      List<LinkData> links = span.getLinks();
      List<LinkData> newLinks = new ArrayList<>(links.size());
      for (int i = 0; i < links.size(); i++) {
        LinkData link = links.get(i);
        MutableAttributes mutable = linkAttributes.get(i);
        newLinks.add(
            mutable.changed
                ? LinkData.create(
                    link.getSpanContext(), mutable.toAttributes(), link.getTotalAttributeCount())
                : link);
      }
      return new TruncatedSpanData(span, spanAttributes, totalAttributeCount, newEvents, newLinks);
    }
  }

  /** A span with replaced attributes, events and links; everything else is delegated. */
  private static final class TruncatedSpanData extends DelegatingSpanData {
    private final Attributes attributes;
    private final int totalAttributeCount;
    private final List<EventData> events;
    private final List<LinkData> links;

    TruncatedSpanData(
        SpanData delegate,
        Attributes attributes,
        int totalAttributeCount,
        List<EventData> events,
        List<LinkData> links) {
      super(delegate);
      this.attributes = attributes;
      this.totalAttributeCount = totalAttributeCount;
      this.events = Collections.unmodifiableList(events);
      this.links = Collections.unmodifiableList(links);
    }

    @Override
    public Attributes getAttributes() {
      return attributes;
    }

    @Override
    public int getTotalAttributeCount() {
      return totalAttributeCount;
    }

    @Override
    public List<EventData> getEvents() {
      return events;
    }

    @Override
    public List<LinkData> getLinks() {
      return links;
    }
  }
}
