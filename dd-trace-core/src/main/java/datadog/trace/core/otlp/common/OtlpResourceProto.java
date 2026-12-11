package datadog.trace.core.otlp.common;

import static datadog.trace.bootstrap.otlp.common.OtlpAttributeVisitor.STRING_ARRAY_ATTRIBUTE;
import static datadog.trace.bootstrap.otlp.common.OtlpAttributeVisitor.STRING_ATTRIBUTE;
import static datadog.trace.core.otlp.common.OtlpCommonProto.LEN_WIRE_TYPE;
import static datadog.trace.core.otlp.common.OtlpCommonProto.writeAttribute;
import static datadog.trace.core.otlp.common.OtlpCommonProto.writeTag;
import static datadog.trace.core.otlp.common.OtlpResourceAttributes.datadogResourceAttributes;
import static datadog.trace.core.otlp.common.OtlpResourceAttributes.traceResourceAttributes;
import static datadog.trace.core.otlp.common.OtlpResourceAttributes.visitResourceAttributes;

import datadog.communication.serialization.GrowableBuffer;
import datadog.communication.serialization.StreamingBuffer;
import datadog.trace.api.Config;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import javax.annotation.Nullable;

/** Provides a canned message for OpenTelemetry's "resource.proto" wire protocol. */
public final class OtlpResourceProto {
  private OtlpResourceProto() {}

  // Built on first use rather than at class initialization, which a native image can run at build
  // time, before the service identity is known
  @Nullable private static volatile byte[] resourceMessage;
  @Nullable private static volatile byte[] resourceMessageWithDatadogAttrs;
  @Nullable private static volatile Map<String, Object> traceAttributes;

  /**
   * Returns the vendor-neutral resource (no {@code datadog.*}), used by the OTLP metric export.
   *
   * @return the encoded resource
   */
  public static byte[] resourceMessage() {
    byte[] message = resourceMessage;
    if (message == null) {
      message = buildResourceMessage(Config.get(), Collections.emptyMap());
      resourceMessage = message;
    }
    return message;
  }

  /**
   * Returns the resource that additionally carries {@code datadog.runtime_id} and process tags
   * (each prefixed {@code datadog.}), used by the SDK trace-metrics export.
   *
   * @return the encoded resource
   */
  public static byte[] resourceMessageWithDatadogAttrs() {
    byte[] message = resourceMessageWithDatadogAttrs;
    if (message == null) {
      message = buildResourceMessage(Config.get(), datadogResourceAttributes(Config.get()));
      resourceMessageWithDatadogAttrs = message;
    }
    return message;
  }

  private static Map<String, Object> traceAttributes() {
    Map<String, Object> attributes = traceAttributes;
    if (attributes == null) {
      attributes = traceResourceAttributes(Config.get());
      traceAttributes = attributes;
    }
    return attributes;
  }

  /**
   * Builds the resource used by the OTLP trace export, carrying the trace's {@code globalTags}.
   * Like {@link #resourceMessage()} but adds the {@code _dd.stats_computed} marker when the SDK is
   * computing OTLP span metrics, so a downstream Agent does not recompute them from the exported
   * spans.
   */
  public static byte[] buildTraceResourceMessage(Map<String, ?> globalTags) {
    return buildResourceMessage(Config.get(), globalTags, traceAttributes());
  }

  static byte[] buildResourceMessage(Config config, Map<String, Object> extraAttributes) {
    return buildResourceMessage(config, config.getGlobalTags(), extraAttributes);
  }

  static byte[] buildResourceMessage(
      Config config, Map<String, ?> globalTags, Map<String, Object> extraAttributes) {
    GrowableBuffer buf = new GrowableBuffer(512);

    visitResourceAttributes(
        config,
        globalTags,
        extraAttributes,
        (key, value) -> writeResourceAttribute(buf, key, value));

    OtlpProtoBuffer protobuf = new OtlpProtoBuffer(buf.capacity());
    int numBytes = protobuf.recordMessage(buf, 1);
    byte[] resourceMessage = new byte[numBytes];
    protobuf.flip().get(resourceMessage);

    return resourceMessage;
  }

  /**
   * {@code value} is a {@link String}, except {@code datadog.process_tags}: a {@code List<String>}.
   */
  private static void writeResourceAttribute(StreamingBuffer buf, String key, Object value) {
    writeTag(buf, 1, LEN_WIRE_TYPE);
    if (value instanceof List) {
      writeAttribute(buf, STRING_ARRAY_ATTRIBUTE, key, value);
    } else {
      writeAttribute(buf, STRING_ATTRIBUTE, key, value);
    }
  }
}
