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

import io.opentelemetry.api.trace.SpanId;
import io.opentelemetry.api.trace.TraceId;
import io.opentelemetry.sdk.trace.IdGenerator;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * An {@link IdGenerator} that produces AWS X-Ray compatible trace IDs and span IDs from a
 * cryptographically secure pseudorandom number generator (CSPRNG), so that the IDs stay unique
 * across AWS Lambda SnapStart restores.
 *
 * <p>{@code io.opentelemetry.contrib.awsxray.AwsXrayIdGenerator} mints its random bits from {@link
 * java.util.concurrent.ThreadLocalRandom}, and the OpenTelemetry SDK's default {@code
 * RandomIdGenerator} does the same. The seed state of {@code ThreadLocalRandom} (and of {@link
 * java.util.Random} generally) lives on the heap, so Lambda captures it in the SnapStart snapshot
 * and restores it byte-identical into every execution environment resumed from that snapshot. Every
 * restored environment therefore replays the same ID sequence: span IDs collide outright, and trace
 * IDs collide whenever two environments mint one within the same wall-clock second, because only
 * the leading 4 bytes of an X-Ray trace ID are time-derived. Colliding IDs make X-Ray and
 * CloudWatch merge or drop segments, with nothing logged.
 *
 * <p>Lambda reseeds the kernel entropy pools on restore, so a {@code NativePRNG}-family {@link
 * SecureRandom} - which reads {@code /dev/urandom} on every call rather than keeping generator
 * state on the heap - keeps producing unique values after a restore without any runtime hook. See
 * <a href="https://docs.aws.amazon.com/lambda/latest/dg/snapstart-uniqueness.html">Handling
 * uniqueness with Lambda SnapStart</a>, which also notes that the {@code DRBG} and {@code SHA1PRNG}
 * algorithms do <em>not</em> guarantee unique values after a restore.
 *
 * <p>The algorithm is requested by name rather than taken from {@code new SecureRandom()}. The
 * no-arg constructor returns whichever {@code SecureRandom} the security providers rank first, and
 * that is only {@code NativePRNG} while the configured seed source is exactly {@code
 * file:/dev/random} or {@code file:/dev/urandom}. A JVM started with the common startup-tuning flag
 * {@code -Djava.security.egd=file:/dev/./urandom} (note the {@code /./}) fails that string match
 * and ranks {@code DRBG} first instead, whose state is heap-resident and snapshot-captured - which
 * would silently reintroduce the very bug this class exists to fix.
 *
 * <p>Trace IDs keep the X-Ray layout of {@code AwsXrayIdGenerator}: the first 4 bytes are the Unix
 * epoch time in seconds, and the remaining 12 bytes are random.
 */
final class SnapStartSafeAwsXrayIdGenerator implements IdGenerator {

  private static final SnapStartSafeAwsXrayIdGenerator INSTANCE =
      new SnapStartSafeAwsXrayIdGenerator();

  private static final Logger logger =
      Logger.getLogger(SnapStartSafeAwsXrayIdGenerator.class.getName());

  /**
   * Preferred first. Both read {@code /dev/urandom} for {@code nextBytes}, but {@code
   * NativePRNGNonBlocking} also avoids {@code /dev/random} for seeding, so it can never block.
   */
  private static final String[] SNAPSHOT_SAFE_ALGORITHMS = {"NativePRNGNonBlocking", "NativePRNG"};

  /**
   * One CSPRNG per thread. {@code SecureRandom#nextBytes} is synchronized, and a single shared
   * instance would serialize span creation across threads.
   */
  private static final ThreadLocal<SecureRandom> RANDOM =
      ThreadLocal.withInitial(SnapStartSafeAwsXrayIdGenerator::newSecureRandom);

  static SnapStartSafeAwsXrayIdGenerator getInstance() {
    return INSTANCE;
  }

  // Visible for testing.
  static SecureRandom newSecureRandom() {
    for (String algorithm : SNAPSHOT_SAFE_ALGORITHMS) {
      try {
        return SecureRandom.getInstance(algorithm);
      } catch (NoSuchAlgorithmException e) {
        // Try the next one. Expected on platforms without /dev/urandom, e.g. Windows.
      }
    }
    SecureRandom fallback = new SecureRandom();
    logger.warning(
        "No NativePRNG SecureRandom available; falling back to "
            + fallback.getAlgorithm()
            + ". Trace and span IDs may repeat across Lambda SnapStart restores. Avoid setting"
            + " -Djava.security.egd to a value other than file:/dev/urandom or file:/dev/random.");
    return fallback;
  }

  private SnapStartSafeAwsXrayIdGenerator() {}

  @Override
  public String generateTraceId() {
    SecureRandom random = RANDOM.get();
    // hi - 4 bytes timestamp, 4 bytes random. low - 8 bytes random.
    // Since the timestamp is included, the trace ID can never be all-zero (invalid).
    long timestampSecs = TimeUnit.MILLISECONDS.toSeconds(System.currentTimeMillis());
    long hiRandom = random.nextInt() & 0xFFFFFFFFL;
    long lowRandom = random.nextLong();
    return TraceId.fromLongs(timestampSecs << 32 | hiRandom, lowRandom);
  }

  @Override
  public String generateSpanId() {
    SecureRandom random = RANDOM.get();
    long id;
    do {
      id = random.nextLong();
    } while (id == 0);
    return SpanId.fromLong(id);
  }

  @Override
  public String toString() {
    return "SnapStartSafeAwsXrayIdGenerator";
  }
}
