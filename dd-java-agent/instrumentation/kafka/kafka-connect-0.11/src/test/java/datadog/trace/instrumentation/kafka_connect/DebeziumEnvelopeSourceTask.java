package datadog.trace.instrumentation.kafka_connect;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.apache.kafka.connect.data.Schema;
import org.apache.kafka.connect.data.SchemaBuilder;
import org.apache.kafka.connect.data.Struct;
import org.apache.kafka.connect.source.SourceRecord;
import org.apache.kafka.connect.source.SourceTask;

public class DebeziumEnvelopeSourceTask extends SourceTask {
  static final long COMMIT_LAG_MILLIS = 5000;

  private String server;
  private String table;
  private String plainTopic;
  private String[] script;
  private Schema keySchema;
  private Schema rowSchema;
  private Schema envelopeSchema;
  private long offset;
  private boolean sent;

  @Override
  public String version() {
    return "1";
  }

  @Override
  public void start(Map<String, String> props) {
    server = props.get("server.name");
    table = props.get("table.name");
    plainTopic = props.get("plain.topic");
    script = props.get("script").split(",");
    String prefix = server + ".public." + table;
    keySchema =
        SchemaBuilder.struct().name(prefix + ".Key").field("id", Schema.INT32_SCHEMA).build();
    rowSchema =
        SchemaBuilder.struct()
            .name(prefix + ".Value")
            .optional()
            .field("id", Schema.INT32_SCHEMA)
            .field("item", Schema.STRING_SCHEMA)
            .build();
    Schema sourceSchema =
        SchemaBuilder.struct()
            .name("io.debezium.connector.postgresql.Source")
            .field("version", Schema.STRING_SCHEMA)
            .field("connector", Schema.STRING_SCHEMA)
            .field("name", Schema.STRING_SCHEMA)
            .field("ts_ms", Schema.INT64_SCHEMA)
            .field("db", Schema.STRING_SCHEMA)
            .field("schema", Schema.STRING_SCHEMA)
            .field("table", Schema.STRING_SCHEMA)
            .build();
    envelopeSchema =
        SchemaBuilder.struct()
            .name(prefix + ".Envelope")
            .field("before", rowSchema)
            .field("after", rowSchema)
            .field("source", sourceSchema)
            .field("op", Schema.STRING_SCHEMA)
            .field("ts_ms", Schema.OPTIONAL_INT64_SCHEMA)
            .build();
  }

  @Override
  public List<SourceRecord> poll() throws InterruptedException {
    if (sent) {
      Thread.sleep(100);
      return null;
    }
    sent = true;
    long commitMillis = System.currentTimeMillis() - COMMIT_LAG_MILLIS;
    List<SourceRecord> records = new ArrayList<>();
    for (String step : script) {
      switch (step) {
        case "c":
          records.add(change("c", null, row("book"), commitMillis));
          break;
        case "u":
          records.add(change("u", row("book"), row("pen"), commitMillis));
          break;
        case "d":
          records.add(change("d", row("book"), null, commitMillis));
          break;
        case "tombstone":
          records.add(record(topic(), keySchema, key(), null, null));
          break;
        case "plain":
          records.add(record(plainTopic, null, null, Schema.STRING_SCHEMA, "hello"));
          break;
        case "plain-null":
          records.add(record(plainTopic, null, null, null, null));
          break;
        default:
          throw new IllegalArgumentException("Unknown step " + step);
      }
    }
    return records;
  }

  @Override
  public void stop() {}

  private SourceRecord change(String op, Struct before, Struct after, long commitMillis) {
    Struct source =
        new Struct(envelopeSchema.field("source").schema())
            .put("version", "3.0.0.Final")
            .put("connector", "postgresql")
            .put("name", server)
            .put("ts_ms", commitMillis)
            .put("db", "inventory")
            .put("schema", "public")
            .put("table", table);
    Struct envelope =
        new Struct(envelopeSchema)
            .put("before", before)
            .put("after", after)
            .put("source", source)
            .put("op", op)
            .put("ts_ms", System.currentTimeMillis());
    return record(topic(), keySchema, key(), envelopeSchema, envelope);
  }

  private SourceRecord record(
      String topic, Schema recordKeySchema, Object key, Schema valueSchema, Object value) {
    return new SourceRecord(
        Collections.singletonMap("server", server),
        Collections.singletonMap("lsn", offset++),
        topic,
        null,
        recordKeySchema,
        key,
        valueSchema,
        value);
  }

  private String topic() {
    return server + ".public." + table;
  }

  private Struct key() {
    return new Struct(keySchema).put("id", 1);
  }

  private Struct row(String item) {
    return new Struct(rowSchema).put("id", 1).put("item", item);
  }
}
