package datadog.trace.core.otlp.common;

import static datadog.trace.core.otlp.common.OtlpCommonProto.LEN_WIRE_TYPE;
import static datadog.trace.core.otlp.common.OtlpCommonProto.writeAttribute;
import static datadog.trace.core.otlp.common.OtlpCommonProto.writeTag;
import static datadog.trace.core.otlp.common.OtlpResourceAttributes.attributeType;
import static datadog.trace.core.otlp.common.OtlpResourceAttributes.datadogResourceAttributes;
import static datadog.trace.core.otlp.common.OtlpResourceAttributes.metricsResourceAttributes;
import static datadog.trace.core.otlp.common.OtlpResourceAttributes.traceResourceAttributes;
import static datadog.trace.core.otlp.common.OtlpResourceAttributes.visitResourceAttributes;
import static java.util.Collections.emptyMap;
import datadog.communication.serialization.GrowableBuffer;
import datadog.communication.serialization.StreamingBuffer;
import datadog.trace.api.Config;
import java.util.Map;

/**
 * Provides a canned message for OpenTelemetry's "resource.proto" wire protocol.
 */
public final class OtlpResourceProto {
  private OtlpResourceProto() {
  }

  /**
   * Vendor-neutral resource (no {@code datadog.*}). Used by the OTLP logs export.
   */
  public static final byte[] RESOURCE_MESSAGE = buildResourceMessage(Config.get(), emptyMap());

  /**
   * Returns the resource used by the OTLP metric export. Adds the Kubernetes pod UID and the
   * container identity (only {@code datadog.*} attribute: the cgroup inode, when the container ID
   * is unknown), so the Agent can add the pod and container tags.
   */
  public static byte[] metricsResourceMessage() {
    return MetricsResource.MESSAGE;
  }

  /**
   * Built on first use, so only the OTLP metric export looks up the pod identity.
   */
  private static final class MetricsResource {
    static final byte[] MESSAGE =
        buildResourceMessage(Config.get(), metricsResourceAttributes(Config.get()));
  }

  /**
   * Resource carrying the shared attributes plus {@code datadog.runtime_id} and process tags (each
   * prefixed {@code datadog.}), without the Kubernetes and container identity. Used by the SDK
   * trace-metrics export.
   */
  public static final byte[] RESOURCE_MESSAGE_WITH_DATADOG_ATTRS =
      buildResourceMessage(Config.get(), datadogResourceAttributes(Config.get()));
  private static final Map<String, Object> TRACE_RESOURCE_ATTRIBUTES =
      traceResourceAttributes(Config.get());

  /**
   * Builds the resource used by the OTLP trace export: the shared attributes and the trace's {@code
   * globalTags}, plus {@code datadog.sdk.semantics}, {@code _dd.sdk.otlp_export} and, when the SDK
   * is computing OTLP span metrics, the {@code _dd.stats_computed} marker, so a downstream Agent
   * does not recompute them from the exported spans. It doesn't carry the Kubernetes and container
   * identity of {@link #metricsResourceMessage()}.
   */
  public static byte[] buildTraceResourceMessage(Map<String, ?> globalTags) {
    return buildResourceMessage(Config.get(), globalTags, TRACE_RESOURCE_ATTRIBUTES);
  }

  static byte[] buildResourceMessage(Config config, Map<String, Object> extraAttributes) {
    return buildResourceMessage(config, config.getGlobalTags(), extraAttributes);
  }

  static byte[] buildResourceMessage(
      Config config,
      Map<String, ?> globalTags,
      Map<String, Object> extraAttributes
  ) {
    GrowableBuffer buf = new GrowableBuffer(512);

    visitResourceAttributes(config, globalTags, extraAttributes, (key, value) -> writeResourceAttribute(
        buf,
        key,
        value
    ));

    OtlpProtoBuffer protobuf = new OtlpProtoBuffer(buf.capacity());
    int numBytes = protobuf.recordMessage(buf, 1);
    byte[] resourceMessage = new byte[numBytes];
    protobuf.flip().get(resourceMessage);

    return resourceMessage;
  }

  private static void writeResourceAttribute(StreamingBuffer buf, String key, Object value) {
    writeTag(buf, 1, LEN_WIRE_TYPE);
    writeAttribute(buf, attributeType(value), key, value);
  }
}
