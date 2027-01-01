package datadog.trace.core.otlp.common;

import static datadog.trace.core.otlp.common.OtlpCommonJson.writeAttribute;
import static datadog.trace.core.otlp.common.OtlpResourceAttributes.attributeType;
import static datadog.trace.core.otlp.common.OtlpResourceAttributes.datadogResourceAttributes;
import static datadog.trace.core.otlp.common.OtlpResourceAttributes.metricsResourceAttributes;
import static datadog.trace.core.otlp.common.OtlpResourceAttributes.traceResourceAttributes;
import static datadog.trace.core.otlp.common.OtlpResourceAttributes.visitResourceAttributes;
import static java.util.Collections.emptyMap;
import datadog.json.JsonWriter;
import datadog.trace.api.Config;
import java.util.Map;

/**
 * Provides a canned JSON fragment for OpenTelemetry's "resource.proto" JSON encoding.
 */
public final class OtlpResourceJson {
  private OtlpResourceJson() {
  }

  /**
   * Vendor-neutral resource (no {@code datadog.*}). Used by the OTLP logs export.
   */
  public static final String RESOURCE_FRAGMENT = buildResourceFragment(Config.get(), emptyMap());

  /**
   * Returns the resource used by the OTLP metric export. Adds the Kubernetes pod UID and the
   * container identity (only {@code datadog.*} attribute: the cgroup inode, when the container ID
   * is unknown), so the Agent can add the pod and container tags.
   */
  public static String metricsResourceFragment() {
    return MetricsResource.FRAGMENT;
  }

  /**
   * Built on first use, so only the OTLP metric export looks up the pod identity.
   */
  private static final class MetricsResource {
    static final String FRAGMENT =
        buildResourceFragment(Config.get(), metricsResourceAttributes(Config.get()));
  }

  /**
   * Resource carrying the shared attributes plus {@code datadog.runtime_id} and process tags (each
   * prefixed {@code datadog.}), without the Kubernetes and container identity. Used by the SDK
   * trace-metrics export.
   */
  public static final String RESOURCE_FRAGMENT_WITH_DATADOG_ATTRS =
      buildResourceFragment(Config.get(), datadogResourceAttributes(Config.get()));
  private static final Map<String, Object> TRACE_RESOURCE_ATTRIBUTES =
      traceResourceAttributes(Config.get());

  public static String buildTraceResourceFragment(Map<String, ?> globalTags) {
    return buildResourceFragment(Config.get(), globalTags, TRACE_RESOURCE_ATTRIBUTES);
  }

  static String buildResourceFragment(Config config, Map<String, Object> extraAttributes) {
    return buildResourceFragment(config, config.getGlobalTags(), extraAttributes);
  }

  static String buildResourceFragment(
      Config config,
      Map<String, ?> globalTags,
      Map<String, Object> extraAttributes
  ) {
    try (JsonWriter writer = new JsonWriter()) {
      writer.beginObject();
      writer.name("attributes").beginArray();

      visitResourceAttributes(config, globalTags, extraAttributes, (key, value) -> writeResourceAttribute(
          writer,
          key,
          value
      ));

      writer.endArray();
      writer.endObject();
      return writer.toString();
    }
  }

  private static void writeResourceAttribute(JsonWriter writer, String key, Object value) {
    writeAttribute(writer, attributeType(value), key, value);
  }
}
