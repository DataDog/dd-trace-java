package datadog.trace.instrumentation.jdbc;

import static datadog.trace.api.datastreams.DataStreamsTags.Direction.OUTBOUND;
import static datadog.trace.api.datastreams.DataStreamsTags.createWithDatabase;

import datadog.trace.api.datastreams.DataStreamsContext;
import datadog.trace.bootstrap.instrumentation.jdbc.DBInfo;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class DatabaseWrites {
  private static final Logger log = LoggerFactory.getLogger(DatabaseWrites.class);

  static final int MAX_DATABASES = 10;

  private static final String UNKNOWN_TYPE = DBInfo.DEFAULT.getType();
  private static final String[] WRITE_OPERATIONS = {
    "INSERT", "UPDATE", "DELETE", "MERGE", "REPLACE", "UPSERT"
  };

  private final Set<String> databases = ConcurrentHashMap.newKeySet();

  static boolean isWrite(Object operation) {
    if (operation == null) {
      return false;
    }
    String keyword = operation.toString();
    for (String write : WRITE_OPERATIONS) {
      if (write.equalsIgnoreCase(keyword)) {
        return true;
      }
    }
    return false;
  }

  DataStreamsContext checkpointFor(DBInfo dbInfo, Object operation) {
    if (!isWrite(operation)) {
      return null;
    }
    String type = dbInfo.getType();
    String host = dbInfo.getHost();
    String name = dbInfo.getDb();
    if (type == null || UNKNOWN_TYPE.equals(type) || host == null || name == null) {
      return null;
    }
    if (!accept(type + '|' + host + '|' + name)) {
      return null;
    }
    return DataStreamsContext.fromTags(createWithDatabase(type, OUTBOUND, host, name));
  }

  private boolean accept(String database) {
    if (databases.contains(database)) {
      return true;
    }
    if (databases.size() >= MAX_DATABASES) {
      log.debug("Not reporting writes to {}: over {} databases", database, MAX_DATABASES);
      return false;
    }
    databases.add(database);
    return true;
  }
}
