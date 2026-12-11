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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.google.common.primitives.Ints;
import io.opentelemetry.api.trace.SpanId;
import io.opentelemetry.api.trace.TraceId;
import io.opentelemetry.sdk.trace.IdGenerator;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class SnapStartSafeAwsXrayIdGeneratorTest {

  private final IdGenerator generator = SnapStartSafeAwsXrayIdGenerator.getInstance();

  /**
   * The whole point of the class is the algorithm, not merely "some SecureRandom". {@code new
   * SecureRandom()} silently yields heap-stateful DRBG when the JVM runs with {@code
   * -Djava.security.egd=file:/dev/./urandom}, which would reintroduce the SnapStart bug. The
   * egd-flagged variant of this test task pins exactly that case.
   */
  @Test
  void usesSnapshotSafeNativePrngAlgorithm() {
    String algorithm = SnapStartSafeAwsXrayIdGenerator.newSecureRandom().getAlgorithm();
    assumeTrue(
        !System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows"),
        "NativePRNG requires /dev/urandom");
    assertThat(algorithm).startsWith("NativePRNG");
    // Explicitly rule out the two algorithms AWS documents as NOT snapshot-safe.
    assertThat(algorithm).isNotEqualTo("DRBG").isNotEqualTo("SHA1PRNG");
  }

  @Test
  void generatesValidTraceIdWithXrayEpochPrefix() {
    int beforeSecs = (int) TimeUnit.MILLISECONDS.toSeconds(System.currentTimeMillis());
    String traceId = generator.generateTraceId();
    int afterSecs = (int) TimeUnit.MILLISECONDS.toSeconds(System.currentTimeMillis());

    assertThat(TraceId.isValid(traceId)).isTrue();

    // Decode the leading 4 bytes, which X-Ray requires to be the Unix epoch time in seconds.
    int epoch = Ints.fromByteArray(hexToBytes(traceId.substring(0, 8)));
    assertThat(epoch).isBetween(beforeSecs, afterSecs);
  }

  @Test
  void generatesValidNonZeroSpanId() {
    for (int i = 0; i < 1000; i++) {
      String spanId = generator.generateSpanId();
      assertThat(SpanId.isValid(spanId)).isTrue();
      assertThat(spanId).isNotEqualTo(SpanId.getInvalid());
    }
  }

  @Test
  void generatesUniqueIds() {
    int count = 10_000;
    Set<String> spanIds = new HashSet<>();
    Set<String> traceIds = new HashSet<>();
    for (int i = 0; i < count; i++) {
      spanIds.add(generator.generateSpanId());
      traceIds.add(generator.generateTraceId());
    }
    assertThat(spanIds).hasSize(count);
    assertThat(traceIds).hasSize(count);
  }

  /**
   * The generator keeps one {@code SecureRandom} per thread. Verify the per-thread instances do not
   * share a seed, which is the failure mode the SnapStart fix is about: two independent sources
   * that replay the same sequence.
   */
  @Test
  void generatesUniqueIdsAcrossThreads() throws Exception {
    int threads = 8;
    int perThread = 2_000;
    ExecutorService executor = Executors.newFixedThreadPool(threads);
    try {
      List<Callable<Set<String>>> tasks =
          Collections.nCopies(
              threads,
              () -> {
                Set<String> ids = new HashSet<>();
                for (int i = 0; i < perThread; i++) {
                  ids.add(generator.generateSpanId());
                }
                return ids;
              });

      Set<String> all = new HashSet<>();
      for (Future<Set<String>> future : executor.invokeAll(tasks)) {
        all.addAll(future.get());
      }
      assertThat(all).hasSize(threads * perThread);
    } finally {
      executor.shutdownNow();
    }
  }

  /**
   * Trace IDs minted within the same second must still differ in their 12 random bytes. Only the
   * leading 4 bytes are time-derived, so a snapshot-replayed PRNG would make these identical.
   */
  @Test
  void traceIdsMintedInTheSameSecondDifferInTheirRandomBytes() {
    Set<String> randomParts =
        IntStream.range(0, 1_000)
            .mapToObj(i -> generator.generateTraceId().substring(8))
            .collect(Collectors.toSet());
    assertThat(randomParts).hasSize(1_000);
  }

  private static byte[] hexToBytes(String hex) {
    byte[] bytes = new byte[hex.length() / 2];
    for (int i = 0; i < bytes.length; i++) {
      bytes[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
    }
    return bytes;
  }
}
