package datadog.trace.instrumentation.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;

import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.sql.JDBCType;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** What {@link QueryParameters} puts on the span for the values bound to a statement. */
class QueryParametersSpanTest {
  private static final String VALUE = "db.query.parameter.";
  private static final String TYPE = "_dd.dbm.query.parameter_type.";
  private static final String TRUNCATED = "_dd.dbm.query.parameters_truncated";

  private static CoreTracer tracer;

  @BeforeAll
  static void createTracer() {
    tracer = CoreTracer.builder().writer(new ListWriter()).build();
  }

  @AfterAll
  static void closeTracer() {
    tracer.close();
  }

  @Test
  void reportsValuesByZeroBasedPositionWithTheirType() {
    Timestamp created = Timestamp.valueOf("2026-01-02 03:04:05.0");
    QueryParameters queryParameters = new QueryParameters();
    queryParameters.bind(1, "setInt", 7);
    queryParameters.bindWithSqlType(2, "8", Types.BIGINT);
    queryParameters.bind(3, "setObject", new BigDecimal("9.5"));
    queryParameters.bindNull(4, Types.VARCHAR);
    queryParameters.bind(5, "setObject", null);
    queryParameters.bind(6, "setBytes", new byte[] {0x0A, (byte) 0xFF});
    queryParameters.bind(7, "setTimestamp", created);
    queryParameters.bindWithSqlType(8, "x", JDBCType.NVARCHAR);

    Map<String, Object> tags = new TreeMap<>();
    tags.put(VALUE + 0, "7");
    tags.put(TYPE + 0, "INTEGER");
    tags.put(VALUE + 1, "8");
    tags.put(TYPE + 1, "BIGINT");
    tags.put(VALUE + 2, "9.5");
    tags.put(TYPE + 2, "NUMERIC");
    tags.put(VALUE + 3, "null");
    tags.put(TYPE + 3, "VARCHAR");
    tags.put(VALUE + 4, "null");
    tags.put(TYPE + 4, "NULL");
    tags.put(VALUE + 5, "0AFF");
    tags.put(TYPE + 5, "VARBINARY");
    tags.put(VALUE + 6, created.toString());
    tags.put(TYPE + 6, "TIMESTAMP");
    tags.put(VALUE + 7, "x");
    tags.put(TYPE + 7, "NVARCHAR");
    assertEquals(tags, applied(queryParameters));
  }

  @Test
  void cutsLongValuesWithoutSplittingACharacter() {
    // the cut falls between the two halves of the emoji, which is left out whole
    String value = repeat('a', 1023) + "\uD83D\uDE00" + repeat('b', 100);
    QueryParameters queryParameters = new QueryParameters();
    queryParameters.bind(1, "setString", value);

    Map<String, Object> tags = applied(queryParameters);

    assertEquals(repeat('a', 1023), tags.get(VALUE + 0));
    assertEquals(true, tags.get(TRUNCATED));
  }

  @Test
  void cutsLongMutableTexts() {
    StringBuilder text = new StringBuilder(repeat('a', 1100));
    QueryParameters queryParameters = new QueryParameters();
    queryParameters.bind(1, "setObject", text);

    Map<String, Object> tags = applied(queryParameters);

    assertEquals(repeat('a', 1024), tags.get(VALUE + 0));
    assertEquals(true, tags.get(TRUNCATED));
  }

  @ParameterizedTest
  @ValueSource(ints = {512, 513})
  void cutsLongBinaryValues(int length) {
    // two hex digits per byte: 512 bytes fit in the value length limit
    byte[] bytes = new byte[length];
    Arrays.fill(bytes, (byte) 0xAB);
    QueryParameters queryParameters = new QueryParameters();
    queryParameters.bind(1, "setBytes", bytes);

    Map<String, Object> tags = applied(queryParameters);

    assertEquals(String.join("", Collections.nCopies(512, "AB")), tags.get(VALUE + 0));
    assertEquals(length > 512 ? true : null, tags.get(TRUNCATED));
  }

  /** A value that can't be turned into a string. */
  static final class FailingValue {
    @Override
    public String toString() {
      throw new IllegalStateException();
    }
  }

  @Test
  void leavesOutValuesThatCannotBeTurnedIntoStrings() {
    QueryParameters queryParameters = new QueryParameters();
    queryParameters.bind(1, "setObject", new FailingValue());
    queryParameters.bind(2, "setInt", 2);

    Map<String, Object> expected = new TreeMap<>();
    expected.put(TYPE + 0, "JAVA_OBJECT");
    expected.put(VALUE + 1, "2");
    expected.put(TYPE + 1, "INTEGER");
    expected.put(TRUNCATED, true);
    assertEquals(expected, applied(queryParameters));
  }

  @Test
  void reportsTheValueAsBoundWhenItChangesBeforeTheExecution() {
    Timestamp created = Timestamp.valueOf("2026-01-02 03:04:05.0");
    String bound = created.toString();
    QueryParameters queryParameters = new QueryParameters();
    queryParameters.bind(1, "setObject", created);
    created.setTime(0);

    assertEquals(bound, applied(queryParameters).get(VALUE + 0));
  }

  @Test
  void keepsOnlyTheTypeOfStreamsWithoutReadingThem() {
    ByteArrayInputStream stream = new ByteArrayInputStream(new byte[] {1, 2, 3});
    QueryParameters queryParameters = new QueryParameters();
    queryParameters.bind(1, "setBinaryStream", stream);

    Map<String, Object> expected = new TreeMap<>();
    expected.put(TYPE + 0, "LONGVARBINARY");
    expected.put(TRUNCATED, true);
    assertEquals(expected, applied(queryParameters));
    assertEquals(3, stream.available());
  }

  @Test
  void leavesOutParametersBeyondTheLimit() {
    QueryParameters queryParameters = new QueryParameters();
    for (int index = 1; index <= QueryParameters.MAX_PARAMETERS + 1; index++) {
      queryParameters.bind(index, "setInt", index);
    }

    Map<String, Object> tags = applied(queryParameters);

    assertEquals(String.valueOf(QueryParameters.MAX_PARAMETERS), tags.get(VALUE + 63));
    assertEquals(null, tags.get(VALUE + 64));
    assertEquals(true, tags.get(TRUNCATED));
  }

  @Test
  void reportsValuesBoundAtAnyPositionInAnyOrder() {
    QueryParameters queryParameters = new QueryParameters();
    queryParameters.bind(10, "setInt", 10);
    queryParameters.bind(1, "setInt", 1);
    queryParameters.bind(QueryParameters.MAX_PARAMETERS, "setInt", 64);

    Map<String, Object> tags = applied(queryParameters);

    assertEquals("10", tags.get(VALUE + 9));
    assertEquals("1", tags.get(VALUE + 0));
    assertEquals("64", tags.get(VALUE + 63));
    assertEquals(null, tags.get(TRUNCATED));
  }

  @Test
  void namedParametersUseTheirName() {
    QueryParameters queryParameters = new QueryParameters();
    queryParameters.bind("order_id", "setLong", 48213L);

    Map<String, Object> expected = new TreeMap<>();
    expected.put(VALUE + "order_id", "48213");
    expected.put(TYPE + "order_id", "BIGINT");
    assertEquals(expected, applied(queryParameters));
  }

  @Test
  void bindingByPositionAfterNameLeavesTheNamesOut() {
    // a name and a position can be the same parameter
    QueryParameters queryParameters = new QueryParameters();
    queryParameters.bind("order_id", "setLong", 48213L);
    queryParameters.bind(1, "setLong", 7L);

    Map<String, Object> expected = new TreeMap<>();
    expected.put(VALUE + 0, "7");
    expected.put(TYPE + 0, "BIGINT");
    expected.put(TRUNCATED, true);
    assertEquals(expected, applied(queryParameters));
  }

  @Test
  void bindingByNameAfterPositionLeavesThePositionsOut() {
    QueryParameters queryParameters = new QueryParameters();
    queryParameters.bind(1, "setLong", 7L);
    queryParameters.bind("order_id", "setLong", 48213L);

    Map<String, Object> expected = new TreeMap<>();
    expected.put(VALUE + "order_id", "48213");
    expected.put(TYPE + "order_id", "BIGINT");
    expected.put(TRUNCATED, true);
    assertEquals(expected, applied(queryParameters));
  }

  @Test
  void namesThatMayBeTheSameParameterLeaveTheEarlierValueOut() {
    // drivers may ignore the case or the prefix of a name
    QueryParameters queryParameters = new QueryParameters();
    queryParameters.bind("ORDER_ID", "setLong", 1L);
    queryParameters.bind("status", "setString", "NEW");
    queryParameters.bind("@order_id", "setLong", 2L);

    Map<String, Object> expected = new TreeMap<>();
    expected.put(VALUE + "status", "NEW");
    expected.put(TYPE + "status", "VARCHAR");
    expected.put(VALUE + "@order_id", "2");
    expected.put(TYPE + "@order_id", "BIGINT");
    expected.put(TRUNCATED, true);
    assertEquals(expected, applied(queryParameters));
  }

  @Test
  void clearForgetsTheValues() {
    QueryParameters queryParameters = new QueryParameters();
    queryParameters.bind(1, "setLong", 48213L);
    queryParameters.clear();

    assertEquals(new TreeMap<>(), applied(queryParameters));
  }

  @Test
  void invalidatedValuesAreLeftOutUntilCleared() {
    QueryParameters queryParameters = new QueryParameters();
    queryParameters.bind(1, "setLong", 48213L);
    queryParameters.invalidate();

    Map<String, Object> expected = new TreeMap<>();
    expected.put(TRUNCATED, true);
    assertEquals(expected, applied(queryParameters));

    queryParameters.clear();
    assertEquals(new TreeMap<>(), applied(queryParameters));
  }

  /** The parameter tags {@link QueryParameters#applyTo} puts on a span, sorted by name. */
  private static Map<String, Object> applied(QueryParameters queryParameters) {
    AgentSpan span = tracer.startSpan("test", "query", null);
    try {
      queryParameters.applyTo(span);
    } finally {
      span.finish();
    }
    Map<String, Object> tags = new TreeMap<>();
    for (Map.Entry<String, Object> tag : span.getTags().entrySet()) {
      if (tag.getKey().startsWith(VALUE) || tag.getKey().startsWith("_dd.dbm.query.")) {
        tags.put(tag.getKey(), tag.getValue());
      }
    }
    return tags;
  }

  private static String repeat(char c, int count) {
    char[] chars = new char[count];
    Arrays.fill(chars, c);
    return new String(chars);
  }
}
