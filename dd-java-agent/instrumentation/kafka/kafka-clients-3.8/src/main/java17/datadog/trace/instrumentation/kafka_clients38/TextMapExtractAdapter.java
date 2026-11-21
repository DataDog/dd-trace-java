package datadog.trace.instrumentation.kafka_clients38;

import static datadog.trace.api.Functions.BASE64_DECODE;
import static datadog.trace.api.Functions.UTF8_BYTES_TO_STRING;
import static datadog.trace.api.telemetry.LogCollector.EXCLUDE_TELEMETRY;
import static datadog.trace.instrumentation.kafka_common.Utils.readProducedTime;

import datadog.context.propagation.CarrierKeys;
import datadog.context.propagation.HeaderSchema;
import datadog.context.propagation.TransientValueConsumer;
import datadog.trace.api.Config;
import datadog.trace.bootstrap.instrumentation.api.AgentPropagation;
import datadog.trace.bootstrap.instrumentation.api.AgentPropagation.ContextVisitor;
import datadog.trace.util.Base64Decoding;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.Headers;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class TextMapExtractAdapter implements ContextVisitor<Headers> {
  private static final Logger log = LoggerFactory.getLogger(TextMapExtractAdapter.class);

  public static final TextMapExtractAdapter GETTER =
      new TextMapExtractAdapter(Config.get().isKafkaClientBase64DecodingEnabled());

  private final Function<byte[], String> headerValueTransformer;
  private final boolean decodeBase64Headers;

  public TextMapExtractAdapter(boolean decodeBase64Headers) {
    this.decodeBase64Headers = decodeBase64Headers;
    if (decodeBase64Headers) {
      this.headerValueTransformer = BASE64_DECODE;
    } else {
      this.headerValueTransformer = UTF8_BYTES_TO_STRING;
    }
  }

  @Override
  public void forEachKey(Headers carrier, AgentPropagation.KeyClassifier classifier) {
    visit(carrier, CarrierKeys.all(), classifier, null);
  }

  /**
   * Visits only the headers whose key is in {@code keys}. A skipped header's value is never read,
   * and a fetched header's key is matched from its bytes, so a header nothing reads (an
   * application's own) costs neither a key decode nor a value copy.
   */
  @Override
  public void forEachKeyValue(
      Headers carrier, Supplier<CarrierKeys> keys, BiConsumer<String, String> visitor) {
    visit(
        carrier,
        keys.get(),
        (key, value) -> {
          visitor.accept(key, value);
          return true;
        },
        // a visitor that takes transient views gets parse-only values without decoding them
        visitor instanceof TransientValueConsumer ? (TransientValueConsumer) visitor : null);
  }

  /**
   * Visits the headers whose key is in {@code keys}, until {@code sink} returns false. If {@code
   * transientSink} isn't null, a fetched header's parse-only value goes to it as a view of its
   * bytes instead of being decoded.
   */
  private void visit(
      Headers carrier,
      CarrierKeys keys,
      AgentPropagation.KeyClassifier sink,
      TransientValueConsumer transientSink) {
    RecordHeaderAccess access = decodeBase64Headers ? null : RecordHeaderAccess.get();
    for (Header header : carrier) {
      String key;
      String value;
      // Subclasses can override the public accessors and change what callers see.
      if (access != null && header.getClass() == RecordHeader.class) {
        RecordHeader recordHeader = (RecordHeader) header;
        key = access.key(recordHeader, keys);
        if (key == null) {
          continue;
        }
        if (transientSink != null) {
          // a matched key is the declared name itself, so this is an identity check
          HeaderSchema schema = keys.header(key);
          if (schema != null && schema.isParseOnly()) {
            CharSequence view = access.asciiValueView(recordHeader);
            if (view != null) {
              transientSink.acceptTransient(schema, key, view);
              continue;
            }
          }
        }
        value = access.utf8Value(recordHeader);
        if (value == null) {
          continue;
        }
      } else {
        key = header.key();
        if (!keys.contains(key)) {
          continue;
        }
        byte[] bytes = header.value();
        if (bytes == null) {
          continue;
        }
        value = headerValueTransformer.apply(bytes);
        if (value == null) {
          // only the Base64 transformer returns null, for a value that doesn't decode
          log.debug(EXCLUDE_TELEMETRY, "Failed to Base64-decode Kafka header '{}', skipping", key);
          continue;
        }
      }
      if (!sink.accept(key, value)) {
        return;
      }
    }
  }

  public long extractTimeInQueueStart(Headers carrier) {
    Header header = carrier.lastHeader(KafkaDecorator.KAFKA_PRODUCED_KEY);
    if (null != header) {
      try {
        byte[] value = decodeBase64Headers ? Base64Decoding.decode(header.value()) : header.value();
        if (value != null) {
          return readProducedTime(value);
        }
        log.debug(EXCLUDE_TELEMETRY, "Unable to get kafka produced time");
      } catch (Exception e) {
        log.debug(EXCLUDE_TELEMETRY, "Unable to get kafka produced time", e);
      }
    }
    return 0;
  }
}
