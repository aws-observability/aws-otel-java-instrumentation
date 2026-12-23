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

import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.annotation.concurrent.Immutable;

/**
 * Exports spans via UDP, using OpenTelemetry's protobuf model. The protobuf modelled spans are
 * Base64 encoded and prefixed with AWS X-Ray specific information before being sent over to {@link
 * UdpSender}.
 *
 * <p>A UDP datagram cannot exceed 65,507 bytes, so a batch that does not fit is split across
 * several datagrams, and a single span that does not fit has its longest string attribute values
 * truncated, see {@link UdpSpanPayload}.
 *
 * <p>This exporter is NOT meant for generic use since the payload is prefixed with AWS X-Ray
 * specific information.
 */
@Immutable
public class AwsXrayUdpSpanExporter implements SpanExporter {

  private static final Logger logger = Logger.getLogger(AwsXrayUdpSpanExporter.class.getName());

  private final AtomicBoolean isShutdown = new AtomicBoolean();

  private final UdpSender sender;
  private final String payloadPrefix;
  private final int maxPayloadSize;

  AwsXrayUdpSpanExporter(UdpSender sender, String payloadPrefix) {
    this.sender = sender;
    this.payloadPrefix = payloadPrefix;
    this.maxPayloadSize =
        UdpSpanPayload.maxPayloadSize(payloadPrefix.getBytes(StandardCharsets.UTF_8).length);
  }

  @Override
  public CompletableResultCode export(Collection<SpanData> spans) {
    if (isShutdown.get()) {
      return CompletableResultCode.ofFailure();
    }
    if (spans.isEmpty()) {
      return CompletableResultCode.ofSuccess();
    }

    try {
      boolean success = true;
      // Split by encoded size so one oversized batch does not drop every span in it
      for (UdpSpanPayload.Payload payload :
          UdpSpanPayload.buildPayloads(
              spans instanceof List ? (List<SpanData>) spans : new ArrayList<>(spans),
              UdpSpanPayload::marshal,
              maxPayloadSize)) {
        byte[] data = payload.getData();
        if (data == null) {
          success = false;
          continue;
        }
        try {
          String message = payloadPrefix + Base64.getEncoder().encodeToString(data);
          sender.send(message.getBytes(StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
          // Keep sending the remaining datagrams
          logger.log(
              Level.SEVERE,
              "Failed to export " + payload.getSpanCount() + " span(s). Error: " + e.getMessage(),
              e);
          success = false;
        }
      }
      return success ? CompletableResultCode.ofSuccess() : CompletableResultCode.ofFailure();
    } catch (Exception e) {
      logger.log(Level.SEVERE, "Failed to export spans. Error: " + e.getMessage(), e);
      return CompletableResultCode.ofFailure();
    }
  }

  @Override
  public CompletableResultCode flush() {
    // TODO: implement
    return CompletableResultCode.ofSuccess();
  }

  @Override
  public CompletableResultCode shutdown() {
    if (!isShutdown.compareAndSet(false, true)) {
      logger.log(Level.INFO, "Calling shutdown() multiple times.");
      return CompletableResultCode.ofSuccess();
    }
    return sender.shutdown();
  }

  // Visible for testing
  UdpSender getSender() {
    return sender;
  }

  // Visible for testing
  String getPayloadPrefix() {
    return payloadPrefix;
  }
}
