package com.datadog.debugger.probe;

import com.datadog.debugger.agent.Configuration;
import com.datadog.debugger.util.MoshiHelper;
import com.squareup.moshi.JsonAdapter;
import com.squareup.moshi.JsonReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import okio.Okio;

public class ProbeDefinitionDeserializer {
  static final JsonAdapter<Configuration> CONFIGURATION_JSON_ADAPTER =
      MoshiHelper.createMoshiConfig().adapter(Configuration.class);
  static final JsonAdapter<MetricProbe> METRIC_PROBE_JSON_ADAPTER =
      MoshiHelper.createMoshiConfig().adapter(MetricProbe.class);
  static final JsonAdapter<LogProbe> LOG_PROBE_JSON_ADAPTER =
      MoshiHelper.createMoshiConfig().adapter(LogProbe.class);
  static final JsonAdapter<SpanProbe> SPAN_PROBE_JSON_ADAPTER =
      MoshiHelper.createMoshiConfig().adapter(SpanProbe.class);
  static final JsonAdapter<TriggerProbe> TRIGGER_PROBE_JSON_ADAPTER =
      MoshiHelper.createMoshiConfig().adapter(TriggerProbe.class);
  static final JsonAdapter<SpanDecorationProbe> SPAN_DECORATION_PROBE_JSON_ADAPTER =
      MoshiHelper.createMoshiConfig().adapter(SpanDecorationProbe.class);

  public static Configuration deserializeConfiguration(byte[] content) throws IOException {
    return deserialize(CONFIGURATION_JSON_ADAPTER, content);
  }

  public static MetricProbe deserializeMetricProbe(byte[] content) throws IOException {
    return deserialize(METRIC_PROBE_JSON_ADAPTER, content);
  }

  public static MetricProbe deserializeMetricProbe(JsonReader reader) throws IOException {
    return METRIC_PROBE_JSON_ADAPTER.fromJson(reader);
  }

  public static LogProbe deserializeLogProbe(byte[] content) throws IOException {
    LogProbe logProbe = deserialize(LOG_PROBE_JSON_ADAPTER, content);
    logProbe.initSamplers();
    return logProbe;
  }

  /**
   * Reads a log probe definition without initializing its samplers and budget: the caller must call
   * {@link LogProbe#initSamplers()}, which rejects an invalid definition. This lets a caller
   * reading several probes from one stream reject a single probe while the reader is still
   * positioned after it.
   */
  public static LogProbe deserializeLogProbeDefinition(JsonReader reader) throws IOException {
    return LOG_PROBE_JSON_ADAPTER.fromJson(reader);
  }

  public static SpanProbe deserializeSpanProbe(byte[] content) throws IOException {
    return deserialize(SPAN_PROBE_JSON_ADAPTER, content);
  }

  public static SpanProbe deserializeSpanProbe(JsonReader reader) throws IOException {
    return SPAN_PROBE_JSON_ADAPTER.fromJson(reader);
  }

  public static TriggerProbe deserializeTriggerProbe(byte[] content) throws IOException {
    TriggerProbe triggerProbe = deserialize(TRIGGER_PROBE_JSON_ADAPTER, content);
    triggerProbe.initSamplers();
    return triggerProbe;
  }

  public static TriggerProbe deserializeTriggerProbe(JsonReader jsonReader) throws IOException {
    TriggerProbe triggerProbe = TRIGGER_PROBE_JSON_ADAPTER.fromJson(jsonReader);
    triggerProbe.initSamplers();
    return triggerProbe;
  }

  public static SpanDecorationProbe deserializeSpanDecorationProbe(byte[] content)
      throws IOException {
    SpanDecorationProbe spanDecorationProbe =
        deserialize(SPAN_DECORATION_PROBE_JSON_ADAPTER, content);
    spanDecorationProbe.initSamplers();
    return spanDecorationProbe;
  }

  public static SpanDecorationProbe deserializeSpanDecorationProbe(JsonReader jsonReader)
      throws IOException {
    SpanDecorationProbe spanDecorationProbe =
        SPAN_DECORATION_PROBE_JSON_ADAPTER.fromJson(jsonReader);
    spanDecorationProbe.initSamplers();
    return spanDecorationProbe;
  }

  private static <T> T deserialize(JsonAdapter<T> adapter, byte[] content) throws IOException {
    return adapter.fromJson(Okio.buffer(Okio.source(new ByteArrayInputStream(content))));
  }
}
