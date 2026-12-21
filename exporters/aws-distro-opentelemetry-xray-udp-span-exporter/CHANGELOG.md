# Release History: aws-distro-opentelemetry-xray-udp-span-exporter

### Unreleased

* Span exports larger than the 65,507 byte UDP datagram limit are split across datagrams instead of being dropped
  with `Message too long`; a single oversized span has its longest string attributes truncated and is marked with
  `aws.otel.udp.truncated`. A failed datagram no longer stops the remaining datagrams from being sent.
  `UdpSender.send` now throws `UncheckedIOException` when a datagram cannot be sent instead of only logging it

### v1.0.0 / 2025-05-15

* Initial release
