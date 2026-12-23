package datadog.trace.instrumentation.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.api.datastreams.DataStreamsTags;
import datadog.trace.bootstrap.instrumentation.jdbc.DBInfo;
import datadog.trace.bootstrap.instrumentation.jdbc.DBQueryInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class DatabaseWritesTest {
  private final DatabaseWrites writes = new DatabaseWrites();

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "INSERT INTO orders VALUES (1)|true",
        "insert into orders values (?) returning id|true",
        "/* from the ORM */ UPDATE orders SET a = 1|true",
        "DELETE FROM orders|true",
        "MERGE INTO orders USING new ON (1 = 1)|true",
        "REPLACE INTO orders VALUES (1)|true",
        "UPSERT INTO orders VALUES (1)|true",
        "SELECT * FROM orders FOR UPDATE|false",
        "WITH new AS (SELECT 1) INSERT INTO orders SELECT * FROM new|false",
        "{call place_order(?)}|false",
        "CREATE TABLE orders (id INT)|false",
        "COMMIT|false",
      })
  void recognisesWritesByTheFirstKeyword(String sql, boolean isWrite) {
    assertEquals(
        isWrite, DatabaseWrites.isWrite(DBQueryInfo.ofPreparedStatement(sql).getOperation()));
    assertEquals(isWrite, DatabaseWrites.isWrite(DBQueryInfo.ofStatement(sql).getOperation()));
  }

  @Test
  void describesTheDatabase() {
    DataStreamsTags tags =
        writes.checkpointFor(database("postgresql", "db-1", "orders"), "INSERT").tags();

    assertTrue(
        tags.hasAllTags(
            new String[] {"direction:out", "type:postgresql", "db.host:db-1", "db.name:orders"}));
    assertEquals(4, tags.nonNullSize());
  }

  @Test
  void ignoresReadsAndDatabasesItCannotIdentify() {
    assertNull(writes.checkpointFor(database("postgresql", "db-1", "orders"), "SELECT"));
    assertNull(writes.checkpointFor(database("postgresql", "db-1", "orders"), null));
    assertNull(writes.checkpointFor(database("postgresql", null, "orders"), "INSERT"));
    assertNull(writes.checkpointFor(database("mysql", "db-1", null), "INSERT"));
    assertNull(writes.checkpointFor(DBInfo.DEFAULT, "INSERT"));
  }

  @Test
  void limitsTheNumberOfDatabases() {
    for (int i = 0; i < DatabaseWrites.MAX_DATABASES; i++) {
      assertNotNull(writes.checkpointFor(database("postgresql", "db-1", "tenant" + i), "INSERT"));
    }
    assertNull(writes.checkpointFor(database("postgresql", "db-1", "one-too-many"), "INSERT"));
    assertNotNull(writes.checkpointFor(database("postgresql", "db-1", "tenant0"), "INSERT"));
  }

  private static DBInfo database(String type, String host, String name) {
    return DBInfo.DEFAULT.toBuilder().type(type).host(host).db(name).build();
  }
}
