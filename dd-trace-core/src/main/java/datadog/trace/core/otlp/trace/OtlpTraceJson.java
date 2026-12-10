package datadog.trace.core.otlp.trace;

import static datadog.trace.api.KnownTags.HTTP_STATUS_CODE;
import static datadog.trace.api.cache.RadixTreeCache.UNSET_STATUS;
import static datadog.trace.bootstrap.instrumentation.api.InstrumentationTags.DD_MEASURED;
import static datadog.trace.bootstrap.instrumentation.api.InstrumentationTags.DD_PARTIAL_VERSION;
import static datadog.trace.bootstrap.instrumentation.api.InstrumentationTags.DD_TOP_LEVEL;
import static datadog.trace.bootstrap.instrumentation.api.InstrumentationTags.DD_WAS_LONG_RUNNING;
import static datadog.trace.bootstrap.otlp.common.OtlpAttributeVisitor.BOOLEAN_ATTRIBUTE;
import static datadog.trace.bootstrap.otlp.common.OtlpAttributeVisitor.DOUBLE_ATTRIBUTE;
import static datadog.trace.bootstrap.otlp.common.OtlpAttributeVisitor.LONG_ATTRIBUTE;
import static datadog.trace.bootstrap.otlp.common.OtlpAttributeVisitor.STRING_ATTRIBUTE;
import static datadog.trace.common.writer.ddagent.TraceMapper.ORIGIN_KEY;
import static datadog.trace.common.writer.ddagent.TraceMapper.PROCESS_TAGS_KEY;
import static datadog.trace.common.writer.ddagent.TraceMapper.SAMPLING_PRIORITY_KEY;
import static datadog.trace.common.writer.ddagent.TraceMapper.THREAD_ID;
import static datadog.trace.common.writer.ddagent.TraceMapper.THREAD_NAME;
import static datadog.trace.core.CoreSpan.ROOT_PROPAGATION_TAGS;
import static datadog.trace.core.otlp.common.OtlpCommonJson.hexSpanId;
import static datadog.trace.core.otlp.common.OtlpCommonJson.hexTraceId;
import static datadog.trace.core.otlp.common.OtlpCommonJson.writeAttribute;
import static datadog.trace.core.otlp.common.OtlpCommonJson.writeBytesAttribute;
import static datadog.trace.core.otlp.common.OtlpTraceFlags.NO_TRACE_FLAGS;
import static datadog.trace.core.otlp.common.OtlpTraceFlags.REMOTE_TRACE_FLAG;
import static datadog.trace.core.otlp.common.OtlpTraceFlags.SAMPLED_TRACE_FLAG;
import static datadog.trace.core.otlp.trace.OtlpSpanAttributes.HTTP_STATUS_CODE_KEY;
import static datadog.trace.core.otlp.trace.OtlpSpanAttributes.HTTP_STATUS_CODE_KEY_DD;
import static datadog.trace.core.otlp.trace.OtlpSpanAttributes.OPERATION_NAME;
import static datadog.trace.core.otlp.trace.OtlpSpanAttributes.RESOURCE_NAME;
import static datadog.trace.core.otlp.trace.OtlpSpanAttributes.SERVICE_NAME_KEY;
import static datadog.trace.core.otlp.trace.OtlpSpanAttributes.SKIPPED_BAGGAGE_KEYS;
import static datadog.trace.core.otlp.trace.OtlpSpanAttributes.SPAN_TYPE;
import static datadog.trace.core.otlp.trace.OtlpSpanAttributes.encodeMetaStruct;
import static datadog.trace.core.otlp.trace.OtlpSpanAttributes.isExportedTagKey;
import static datadog.trace.core.otlp.trace.OtlpSpanKind.spanKind;
import static java.util.Collections.emptySet;

import datadog.communication.serialization.GrowableBuffer;
import datadog.communication.serialization.msgpack.MsgPackWriter;
import datadog.json.JsonWriter;
import datadog.trace.api.Config;
import datadog.trace.api.DDTags;
import datadog.trace.api.KnownTagCodec;
import datadog.trace.api.TagMap;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanLink;
import datadog.trace.bootstrap.instrumentation.api.UTF8BytesString;
import datadog.trace.core.DDSpan;
import datadog.trace.core.Metadata;
import datadog.trace.core.MetadataConsumer;
import datadog.trace.core.PendingTrace;
import datadog.trace.core.propagation.PropagationTags;
import datadog.trace.core.propagation.PropagationTags.SamplingState;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Provides writers for OpenTelemetry's "trace.proto" JSON encoding. */
public final class OtlpTraceJson {

  private OtlpTraceJson() {}

  /** Writes one complete {@code Span} JSON object. */
  public static void writeSpan(
      JsonWriter writer, DDSpan span, MetaWriter metaWriter, List<? extends AgentSpanLink> links) {
    PropagationTags propagationTags = span.spanContext().getPropagationTags();
    SamplingState samplingState = propagationTags.samplingState();

    writer.beginObject();

    writer.name("traceId").value(hexTraceId(span.getTraceId()));
    writer.name("spanId").value(hexSpanId(span.getSpanId()));

    String tracestate = propagationTags.getW3CTracestate(samplingState);
    if (tracestate != null) {
      writer.name("traceState").value(tracestate);
    }

    if (span.getParentId() != 0) {
      writer.name("parentSpanId").value(hexSpanId(span.getParentId()));
    }

    int traceFlags = NO_TRACE_FLAGS;
    if (samplingState.getSamplingPriority() > 0) {
      traceFlags |= SAMPLED_TRACE_FLAG;
    }
    if (span.spanContext().isRemote()) {
      traceFlags |= REMOTE_TRACE_FLAG;
    }
    if (traceFlags != NO_TRACE_FLAGS) {
      writer.name("flags").value(traceFlags);
    }

    writer.name("name").value(span.getResourceName().toString());
    writer.name("kind").value(spanKind(span.spanContext().getSpanKindString()));
    writer.name("startTimeUnixNano").value(Long.toString(span.getStartTime()));
    writer
        .name("endTimeUnixNano")
        .value(Long.toString(span.getStartTime() + PendingTrace.getDurationNano(span)));

    writer.name("attributes").beginArray();
    if (!Config.get().getServiceName().equals(span.getServiceName())) {
      writeSpanTag(writer, SERVICE_NAME_KEY, span.getServiceName());
    }
    writeSpanTag(writer, RESOURCE_NAME, span.getResourceName());
    writeSpanTag(writer, OPERATION_NAME, span.getOperationName());
    if (span.getSpanType() != null) {
      writeSpanTag(writer, SPAN_TYPE, span.getSpanType());
    }
    // Export root propagation tags on the span selected by the collector for sampling tags,
    // including when the exported trace contains no local root span.
    Map<String, Object> reports = span.getMetaStruct();
    Set<String> structuredKeys = emptySet();
    if (!reports.isEmpty()) {
      structuredKeys = new HashSet<>(reports.size(), 1.0f);
      GrowableBuffer reportBuffer = new GrowableBuffer(1024);
      MsgPackWriter reportWriter = new MsgPackWriter(reportBuffer);
      for (Map.Entry<String, Object> report : reports.entrySet()) {
        byte[] encoded = encodeMetaStruct(report.getValue(), reportWriter, reportBuffer);
        if (encoded != null) {
          writeBytesAttribute(writer, report.getKey(), encoded);
          structuredKeys.add(report.getKey());
        }
      }
    }
    metaWriter.structuredKeys = structuredKeys;
    try {
      span.processTagsAndBaggage(
          metaWriter, metaWriter.includeSamplingTags ? ROOT_PROPAGATION_TAGS : 0);
    } finally {
      metaWriter.structuredKeys = emptySet();
    }
    writer.endArray();

    if (!links.isEmpty()) {
      writer.name("links").beginArray();
      for (AgentSpanLink link : links) {
        writeSpanLink(writer, link);
      }
      writer.endArray();
    }

    if (span.isError()) {
      writer.name("status").beginObject();
      Object errorMessage = span.getTag(DDTags.ERROR_MSG);
      if (errorMessage instanceof String) {
        writer.name("message").value((String) errorMessage);
      }
      writer.name("code").value(2); // STATUS_CODE_ERROR
      writer.endObject();
    }

    writer.endObject();
  }

  /** Writes one complete {@code SpanLink} JSON object. */
  public static void writeSpanLink(JsonWriter writer, AgentSpanLink spanLink) {
    writer.beginObject();

    writer.name("traceId").value(hexTraceId(spanLink.traceId()));
    writer.name("spanId").value(hexSpanId(spanLink.spanId()));
    if (!spanLink.traceState().isEmpty()) {
      writer.name("traceState").value(spanLink.traceState());
    }

    Map<?, ?> attributes = spanLink.attributes().asMap();
    if (!attributes.isEmpty()) {
      writer.name("attributes").beginArray();
      attributes.forEach(
          (key, value) -> writeAttribute(writer, STRING_ATTRIBUTE, key.toString(), value));
      writer.endArray();
    }

    writer.name("flags").value(spanLink.traceFlags() & 0xff);

    writer.endObject();
  }

  private static void writeSpanTag(
      JsonWriter writer, Integer direction, TagMap.EntryReader tagEntry) {
    // OTLP is the OpenTelemetry wire format, but the rename itself is opt-in: emit the
    // OpenTelemetry-namespace name only when OTel semantics are enabled, else the entry's own
    // (Datadog) name, so existing consumers keep seeing Datadog names until they opt in. A few
    // OpenTelemetry names depend on the span's direction (peer.port is server.port on a client).
    boolean otelSemantics = Config.get().isTraceOtelSemanticsEnabled();
    String key = otelSemantics ? tagEntry.openTelemetryTag(direction) : tagEntry.tag();
    switch (tagEntry.type()) {
      case TagMap.EntryReader.BOOLEAN:
        writeAttribute(writer, BOOLEAN_ATTRIBUTE, key, tagEntry.objectValue());
        break;
      case TagMap.EntryReader.INT:
      case TagMap.EntryReader.LONG:
        writeAttribute(writer, LONG_ATTRIBUTE, key, tagEntry.objectValue());
        break;
      case TagMap.EntryReader.FLOAT:
      case TagMap.EntryReader.DOUBLE:
        writeAttribute(writer, DOUBLE_ATTRIBUTE, key, tagEntry.objectValue());
        break;
      default:
        if (tagEntry.tagId() == HTTP_STATUS_CODE) {
          try {
            long status = Long.parseLong(tagEntry.stringValue());
            writeAttribute(
                writer, otelSemantics ? HTTP_STATUS_CODE_KEY : HTTP_STATUS_CODE_KEY_DD, status);
            return;
          } catch (NumberFormatException ignored) {
            // Preserve opaque manual tags that are not signed-integer status values.
          }
        }
        writeAttribute(writer, STRING_ATTRIBUTE, key, tagEntry.stringValue());
    }
  }

  private static void writeSpanTag(JsonWriter writer, UTF8BytesString key, CharSequence value) {
    writeAttribute(writer, key, value.toString());
  }

  private static void writeSpanTag(JsonWriter writer, UTF8BytesString key, long value) {
    writeAttribute(writer, key, value);
  }

  public static class MetaWriter implements MetadataConsumer {
    private Set<String> structuredKeys = emptySet();
    private final JsonWriter writer;
    private final OtlpSpanAttributes.Writer<JsonWriter> spanTags;

    private boolean includeProcessTags;
    private boolean includeSamplingTags;

    public MetaWriter(JsonWriter writer) {
      this.writer = writer;
      this.spanTags = new OtlpSpanAttributes.Writer<>(writer, OtlpTraceJson::writeSpanTag);
    }

    /** Call this to ensure process tags are written out for the next span. */
    public void includeProcessTags() {
      includeProcessTags = true;
    }

    /** Call this to ensure sampling tags are written out for the next span. */
    public void includeSamplingTags() {
      includeSamplingTags = true;
    }

    @Override
    public void accept(Metadata metadata) {
      if ((includeSamplingTags || metadata.topLevel()) && metadata.hasSamplingPriority()) {
        writeSpanTag(writer, SAMPLING_PRIORITY_KEY, metadata.samplingPriority());
      }
      if (metadata.measured()) {
        writeSpanTag(writer, DD_MEASURED, 1);
      }
      if (metadata.topLevel()) {
        writeSpanTag(writer, DD_TOP_LEVEL, 1);
      }

      if (metadata.longRunningVersion() != 0) {
        if (metadata.longRunningVersion() > 0) {
          writeSpanTag(writer, DD_PARTIAL_VERSION, metadata.longRunningVersion());
        } else {
          writeSpanTag(writer, DD_WAS_LONG_RUNNING, 1);
        }
      }

      writeSpanTag(writer, THREAD_ID, metadata.getThreadId());
      writeSpanTag(writer, THREAD_NAME, metadata.getThreadName());
      if (metadata.getHttpStatusCode() != UNSET_STATUS) {
        writeSpanTag(
            writer,
            Config.get().isTraceOtelSemanticsEnabled()
                ? HTTP_STATUS_CODE_KEY
                : HTTP_STATUS_CODE_KEY_DD,
            metadata.getHttpStatusCode());
      }
      if (metadata.getOrigin() != null) {
        writeSpanTag(writer, ORIGIN_KEY, metadata.getOrigin());
      }
      if (includeProcessTags && metadata.processTags() != null) {
        writeSpanTag(writer, PROCESS_TAGS_KEY, metadata.processTags());
      }

      TagMap tags = metadata.getTags();
      // The direction is computed once per span; boxing -1..2 hits the Integer cache.
      Integer direction = KnownTagCodec.directionOf(tags);
      boolean otelSemantics = Config.get().isTraceOtelSemanticsEnabled();

      // Baggage carries the propagation tags (e.g. the _dd.p.dm sampling decision maker) and any
      // baggage items injected as tags, as in the Datadog mappers. Span tags and the attributes
      // written directly above win when they are exported under the same key, which keeps OTLP
      // attribute keys unique without dropping baggage whose exported key differs.
      for (Map.Entry<String, String> entry : metadata.getBaggage().entrySet()) {
        if (structuredKeys.contains(entry.getKey())
            || SKIPPED_BAGGAGE_KEYS.contains(entry.getKey())
            || isExportedTagKey(tags, entry.getKey(), direction, otelSemantics)) {
          continue;
        }
        writeAttribute(writer, STRING_ATTRIBUTE, entry.getKey(), entry.getValue());
      }

      // global tags are left to the resource
      spanTags.write(metadata, direction, structuredKeys);

      // reset for next span
      includeProcessTags = false;
      includeSamplingTags = false;
    }
  }
}
