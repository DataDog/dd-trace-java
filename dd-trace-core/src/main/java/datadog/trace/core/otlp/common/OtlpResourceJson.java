package datadog.trace.core.otlp.common;

import static datadog.trace.bootstrap.otlp.common.OtlpAttributeVisitor.STRING_ARRAY_ATTRIBUTE;
import static datadog.trace.bootstrap.otlp.common.OtlpAttributeVisitor.STRING_ATTRIBUTE;
import static datadog.trace.core.otlp.common.OtlpCommonJson.writeAttribute;
import static datadog.trace.core.otlp.common.OtlpResourceAttributes.datadogResourceAttributes;
import static datadog.trace.core.otlp.common.OtlpResourceAttributes.traceResourceAttributes;
import static datadog.trace.core.otlp.common.OtlpResourceAttributes.visitResourceAttributes;

import datadog.json.JsonWriter;
import datadog.trace.api.Config;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import javax.annotation.Nullable;

/** Provides a canned JSON fragment for OpenTelemetry's "resource.proto" JSON encoding. */
public final class OtlpResourceJson {
  private OtlpResourceJson() {}

  // Built on first use rather than at class initialization, which a native image can run at build
  // time, before the service identity is known
  @Nullable private static volatile String resourceFragment;
  @Nullable private static volatile String resourceFragmentWithDatadogAttrs;
  @Nullable private static volatile Map<String, Object> traceAttributes;

  /**
   * Returns the vendor-neutral resource (no {@code datadog.*}), used by the OTLP metric export.
   *
   * @return the JSON fragment of the resource
   */
  public static String resourceFragment() {
    String fragment = resourceFragment;
    if (fragment == null) {
      fragment = buildResourceFragment(Config.get(), Collections.emptyMap());
      resourceFragment = fragment;
    }
    return fragment;
  }

  /**
   * Returns the resource that additionally carries {@code datadog.runtime_id} and process tags
   * (each prefixed {@code datadog.}), used by the SDK trace-metrics export.
   *
   * @return the JSON fragment of the resource
   */
  public static String resourceFragmentWithDatadogAttrs() {
    String fragment = resourceFragmentWithDatadogAttrs;
    if (fragment == null) {
      fragment = buildResourceFragment(Config.get(), datadogResourceAttributes(Config.get()));
      resourceFragmentWithDatadogAttrs = fragment;
    }
    return fragment;
  }

  private static Map<String, Object> traceAttributes() {
    Map<String, Object> attributes = traceAttributes;
    if (attributes == null) {
      attributes = traceResourceAttributes(Config.get());
      traceAttributes = attributes;
    }
    return attributes;
  }

  public static String buildTraceResourceFragment(Map<String, ?> globalTags) {
    return buildResourceFragment(Config.get(), globalTags, traceAttributes());
  }

  static String buildResourceFragment(Config config, Map<String, Object> extraAttributes) {
    return buildResourceFragment(config, config.getGlobalTags(), extraAttributes);
  }

  static String buildResourceFragment(
      Config config, Map<String, ?> globalTags, Map<String, Object> extraAttributes) {
    try (JsonWriter writer = new JsonWriter()) {
      writer.beginObject();
      writer.name("attributes").beginArray();

      visitResourceAttributes(
          config,
          globalTags,
          extraAttributes,
          (key, value) -> writeResourceAttribute(writer, key, value));

      writer.endArray();
      writer.endObject();
      return writer.toString();
    }
  }

  /**
   * {@code value} is a {@link String}, except {@code datadog.process_tags}: a {@code List<String>}.
   */
  private static void writeResourceAttribute(JsonWriter writer, String key, Object value) {
    if (value instanceof List) {
      writeAttribute(writer, STRING_ARRAY_ATTRIBUTE, key, value);
    } else {
      writeAttribute(writer, STRING_ATTRIBUTE, key, value);
    }
  }
}
