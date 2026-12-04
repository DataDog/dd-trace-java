package datadog.trace.bootstrap.instrumentation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import datadog.trace.bootstrap.instrumentation.jdbc.DBQueryInfo;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.tabletest.junit.TableTest;

class DBQueryInfoTest {

  @TableTest({
    "scenario                     | operation | sql                                                                                                                                        ",
    "insert                       | INSERT    | \"INSERT INTO table_name (column1, column2, column3, ...) VALUES (value1, value2, value3, ...)\"                                           ",
    "insert with sql commenter    | INSERT    | \"/*ddps='SqlCommenter',dddbs='my-service'*/ INSERT INTO table_name (column1, column2, column3, ...) VALUES (value1, value2, value3, ...)\"",
    "insert with customer comment | INSERT    | \"INSERT /*my-customer-comment*/ INTO table_name (column1, column2, column3, ...) VALUES (value1, value2, value3, ...)\"                   ",
    "update                       | UPDATE    | \"UPDATE table_name SET column1 = value1, column2 = value2, WHERE condition;\"                                                             ",
    "update with sql commenter    | UPDATE    | \"/*ddps='SqlCommenter',dddbs='my-service'*/ UPDATE table_name SET column1 = value1, column2 = value2, WHERE condition;\"                  ",
    "update with customer comment | UPDATE    | \"UPDATE /*my-customer-comment*/ table_name SET column1 = value1, column2 = value2, WHERE condition;\"                                     ",
    "select                       | SELECT    | \"SELECT * FROM TABLE WHERE condition\"                                                                                                    ",
    "select with sql commenter    | SELECT    | \"/*ddps='SqlCommenter',dddbs='my-service'*/ SELECT * FROM TABLE WHERE condition\"                                                         ",
    "call                         | CALL      | \"{CALL STORED_PROC()}\"                                                                                                                   ",
    "call with customer comment   | CALL      | \"{CALL /*my-customer-comment*/ STORED_PROC()}\"                                                                                           ",
    "call with sql commenter      | CALL      | \"/*ddps='SqlCommenter',dddbs='my-service'*/ {CALL STORED_PROC()}\"                                                                        "
  })
  void extractOperationName(String operation, String sql) {
    // when
    DBQueryInfo info = new DBQueryInfo(sql);

    // then
    assertEquals(operation, info.getOperation().toString());
  }

  /** Other tracers must reproduce these values, which are computed outside of the tracer. */
  static Stream<Arguments> statementHashes() {
    return Stream.of(
        // published FNV-1a 64-bit test vectors: 0xaf63dc4c8601ec8c and 0x85944171f73967e8
        arguments("a", "-5808556873153909620"),
        arguments("foobar", "-8821353812377114648"),
        arguments("SELECT 1", "1846049006458406130"),
        arguments("SELECT * FROM orders WHERE id = ?", "-3794175747871737656"),
        // the hash covers the two UTF-8 bytes of the u with umlaut
        arguments(
            "SELECT * FROM commandes WHERE ville = 'Z\u00fcrich' AND nom = ?",
            "8131584197893507500"));
  }

  @ParameterizedTest
  @MethodSource("statementHashes")
  void statementHashIsTheSignedDecimalFnv1aOfTheUtf8Bytes(String sql, String statementHash) {
    assertEquals(statementHash, DBQueryInfo.statementHash(sql));
  }

  @Test
  void preparedStatementHashIsComputedOnceFromTheRawSql() {
    String sql = "SELECT * FROM orders WHERE id = 42 AND note = 'DBQueryInfoTest'";

    DBQueryInfo info = DBQueryInfo.ofPreparedStatementWithHash(sql);

    assertNotEquals(sql, info.getSql().toString());
    assertEquals(DBQueryInfo.statementHash(sql), info.getStatementHash());
    assertSame(info, DBQueryInfo.ofPreparedStatementWithHash(sql));
    // statements whose comment doesn't carry the hash keep the cached info, without one
    DBQueryInfo withoutHash = DBQueryInfo.ofPreparedStatement(sql);
    assertNull(withoutHash.getStatementHash());
    assertSame(withoutHash.getSql(), info.getSql());
  }
}
