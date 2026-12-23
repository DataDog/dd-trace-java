package datadog.trace.instrumentation.kafka_connect;

import static datadog.trace.api.datastreams.DataStreamsTags.Direction.INBOUND;
import static datadog.trace.api.datastreams.PathwayContext.PROPAGATION_KEY_BASE64;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.traceConfig;
import static java.nio.charset.StandardCharsets.UTF_8;

import datadog.trace.api.Config;
import datadog.trace.api.datastreams.AgentDataStreamsMonitoring;
import datadog.trace.api.datastreams.DataStreamsContext;
import datadog.trace.api.datastreams.DataStreamsTags;
import datadog.trace.api.datastreams.PathwayContext;
import datadog.trace.api.datastreams.StatsPoint;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import java.util.Base64;
import java.util.function.Consumer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Headers;
import org.apache.kafka.connect.data.Field;
import org.apache.kafka.connect.data.Struct;
import org.apache.kafka.connect.source.SourceRecord;

public final class DebeziumSourceCheckpoint {
  private static final ThreadLocal<State> STATE =
      new ThreadLocal<State>() {
        @Override
        protected State initialValue() {
          return new State();
        }
      };

  private final String type;
  private final String table;
  private final long commitMillis;

  private DebeziumSourceCheckpoint(String type, String table, long commitMillis) {
    this.type = type;
    this.table = table;
    this.commitMillis = commitMillis;
  }

  public static void beforeTransform(Object record) {
    if (!(record instanceof SourceRecord)) {
      return;
    }
    State state = STATE.get();
    state.next = null;
    DebeziumSourceCheckpoint lastDelete = state.lastDelete;
    String lastDeleteTopic = state.lastDeleteTopic;
    state.lastDelete = null;
    state.lastDeleteTopic = null;
    if (!traceConfig().isDataStreamsEnabled()) {
      return;
    }
    SourceRecord sourceRecord = (SourceRecord) record;
    Object value = sourceRecord.value();
    if (value == null) {
      if (lastDelete != null && lastDeleteTopic != null) {
        if (lastDeleteTopic.equals(sourceRecord.topic())) {
          state.next = lastDelete;
        }
      }
      return;
    }
    if (!(value instanceof Struct)) {
      return;
    }
    Struct envelope = (Struct) value;
    Object op = field(envelope, "op");
    Object source = field(envelope, "source");
    if (!(op instanceof String) || !(source instanceof Struct)) {
      return;
    }
    DebeziumSourceCheckpoint checkpoint = fromSource((Struct) source);
    if (checkpoint == null) {
      return;
    }
    state.next = checkpoint;
    if ("d".equals(op)) {
      state.lastDelete = checkpoint;
      state.lastDeleteTopic = sourceRecord.topic();
    }
  }

  public static void afterConvert(ProducerRecord<?, ?> producerRecord) {
    State state = STATE.get();
    DebeziumSourceCheckpoint next = state.next;
    if (next == null) {
      return;
    }
    state.next = null;
    if (producerRecord != null) {
      next.inject(producerRecord);
    }
  }

  private void inject(ProducerRecord<?, ?> producerRecord) {
    Config config = Config.get();
    if (!config.isKafkaClientPropagationEnabled()
        || config.isKafkaClientPropagationDisabledForTopic(producerRecord.topic())) {
      return;
    }
    Headers headers = producerRecord.headers();
    if (headers.lastHeader(PROPAGATION_KEY_BASE64) != null) {
      return;
    }
    AgentDataStreamsMonitoring dataStreams = AgentTracer.get().getDataStreamsMonitoring();
    PathwayContext pathway = dataStreams.newPathwayContext();
    pathway.setCheckpoint(
        DataStreamsContext.create(DataStreamsTags.create(type, INBOUND, table), commitMillis, 0),
        PointSink.INSTANCE);
    try {
      String encoded = pathway.encode();
      if (encoded == null) {
        return;
      }
      byte[] value = encoded.getBytes(UTF_8);
      if (config.isKafkaClientBase64DecodingEnabled()) {
        value = Base64.getEncoder().encode(value);
      }
      headers.add(PROPAGATION_KEY_BASE64, value);
    } catch (Throwable ignored) {
    }
  }

  static DebeziumSourceCheckpoint fromSource(Struct source) {
    Object connector = field(source, "connector");
    if (!(connector instanceof String) || ((String) connector).isEmpty()) {
      return null;
    }
    Object table = field(source, "table");
    if (!(table instanceof String) || ((String) table).isEmpty()) {
      table = field(source, "collection");
      if (!(table instanceof String) || ((String) table).isEmpty()) {
        return null;
      }
    }
    StringBuilder name = new StringBuilder();
    appendPart(name, field(source, "db"));
    appendPart(name, field(source, "schema"));
    appendPart(name, table);
    Object tsMs = field(source, "ts_ms");
    long commitMillis = tsMs instanceof Long && (Long) tsMs > 0 ? (Long) tsMs : 0;
    return new DebeziumSourceCheckpoint((String) connector, name.toString(), commitMillis);
  }

  String type() {
    return type;
  }

  String table() {
    return table;
  }

  long commitMillis() {
    return commitMillis;
  }

  private static void appendPart(StringBuilder name, Object part) {
    if (part instanceof String && !((String) part).isEmpty()) {
      if (name.length() > 0) {
        name.append('.');
      }
      name.append((String) part);
    }
  }

  private static Object field(Struct struct, String name) {
    Field field = struct.schema().field(name);
    return field == null ? null : struct.get(field);
  }

  static final class State {
    DebeziumSourceCheckpoint next;
    DebeziumSourceCheckpoint lastDelete;
    String lastDeleteTopic;
  }

  static final class PointSink implements Consumer<StatsPoint> {
    static final PointSink INSTANCE = new PointSink();

    @Override
    public void accept(StatsPoint point) {
      AgentTracer.get().getDataStreamsMonitoring().add(point);
    }
  }
}
