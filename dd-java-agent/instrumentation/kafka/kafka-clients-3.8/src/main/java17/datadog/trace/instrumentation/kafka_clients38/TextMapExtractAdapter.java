package datadog.trace.instrumentation.kafka_clients38;

import static datadog.trace.api.Functions.BASE64_DECODE;
import static datadog.trace.api.Functions.UTF8_BYTES_TO_STRING;
import static datadog.trace.api.telemetry.LogCollector.EXCLUDE_TELEMETRY;
import static datadog.trace.instrumentation.kafka_common.Utils.readProducedTime;

import datadog.trace.api.Config;
import datadog.trace.bootstrap.instrumentation.api.AgentPropagation;
import datadog.trace.bootstrap.instrumentation.api.AgentPropagation.ContextVisitor;
import datadog.trace.util.Base64Decoding;
import java.util.function.Function;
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
    RecordHeaderAccess access = decodeBase64Headers ? null : RecordHeaderAccess.get();
    for (Header header : carrier) {
      String key;
      String value;
      // Subclasses can override the public accessors and change what callers see.
      if (access != null && header.getClass() == RecordHeader.class) {
        RecordHeader recordHeader = (RecordHeader) header;
        key = access.key(recordHeader);
        value = access.utf8Value(recordHeader);
        if (value == null) {
          continue;
        }
      } else {
        key = header.key();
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
      if (!classifier.accept(key, value)) {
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
