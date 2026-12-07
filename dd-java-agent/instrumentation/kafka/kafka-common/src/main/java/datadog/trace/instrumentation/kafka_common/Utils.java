package datadog.trace.instrumentation.kafka_common;

import static datadog.context.propagation.Propagators.defaultPropagator;
import static datadog.trace.bootstrap.instrumentation.api.AgentSpan.fromContext;

import datadog.context.Context;
import datadog.context.propagation.CarrierSetter;
import datadog.trace.api.datastreams.DataStreamsTransactionTracker;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.Baggage;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.Headers;

public final class Utils {
  private Utils() {} // prevent instantiation

  public static DataStreamsTransactionTracker.TransactionSourceReader
      DSM_TRANSACTION_SOURCE_READER =
          (source, headerName) -> {
            try {
              // Kafka headers declare no charset. Keep the existing JVM default for application
              // transaction IDs so changing the decoder does not change checkpoint correlation.
              return new String(
                  ((Headers) source).lastHeader(headerName).value(), Charset.defaultCharset());
            } catch (Throwable ignored) {
              return null;
            }
          };

  /**
   * Reads the produce time a producer wrote to its header, as 8 big-endian bytes.
   *
   * @throws IllegalArgumentException if {@code bytes} isn't 8 bytes long
   */
  public static long readProducedTime(byte[] bytes) {
    if (bytes.length != Long.BYTES) {
      throw new IllegalArgumentException("Expected 8 bytes, got " + bytes.length);
    }
    long time = 0;
    for (byte b : bytes) {
      time = (time << 8) | (b & 0xff);
    }
    return time;
  }

  /**
   * Whether {@code headers} holds any header. {@link Headers#toArray()} would copy the headers of
   * every record that has some, just to check.
   */
  public static boolean hasHeaders(Headers headers) {
    return headers.iterator().hasNext();
  }

  /**
   * Uses the record's baggage when present, otherwise retaining the caller's baggage.
   *
   * <p>Record baggage replaces the caller's baggage as a whole, matching trace-context precedence.
   * When forwarding reused headers, update or remove the record's {@code baggage} header to
   * propagate caller changes.
   */
  public static Context withExtractedBaggage(Context context, Context extracted) {
    Baggage baggage = Baggage.fromContext(extracted);
    return baggage == null ? context : context.with(baggage);
  }

  /** Injects the context, suppressing baggage for invalid spans. */
  public static <C> void injectContext(Context context, C carrier, CarrierSetter<C> setter) {
    AgentSpan span = fromContext(context);
    if (span != null && !span.isValid()) {
      // Use the invalid span alone to suppress caller baggage while preserving any DSM pathway.
      context = span;
    }
    defaultPropagator().inject(context, carrier, setter);
  }

  // this method is used in kafka-clients and kafka-streams instrumentations
  public static long computePayloadSizeBytes(ConsumerRecord<?, ?> val) {
    long headersSize = 0;
    Headers headers = val.headers();
    if (headers != null)
      for (Header h : headers) {
        int valueSize = h.value() == null ? 0 : h.value().length;
        headersSize += valueSize + h.key().getBytes(StandardCharsets.UTF_8).length;
      }
    return headersSize + val.serializedKeySize() + val.serializedValueSize();
  }
}
