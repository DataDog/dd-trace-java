package datadog.trace.bootstrap.instrumentation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import datadog.trace.bootstrap.instrumentation.jdbc.DBQueryInfo;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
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

  /** These values are computed outside of the tracer, from the SQL without its values. */
  static Stream<Arguments> statementHashes() {
    return Stream.of(
        // published FNV-1a 64-bit test vectors: 0xaf63dc4c8601ec8c and 0x85944171f73967e8
        arguments("a", "-5808556873153909620"),
        arguments("foobar", "-8821353812377114648"),
        // the hash of "SELECT " and the NUL that replaces the literal
        arguments("SELECT 1", "1846102882528188469"),
        arguments("SELECT * FROM orders WHERE id = ?", "-3794175747871737656"),
        // the hash covers the two UTF-8 bytes of the a with umlaut
        arguments("SELECT * FROM st\u00e4dte WHERE nom = ?", "-5572944629137731515"));
  }

  @ParameterizedTest
  @MethodSource("statementHashes")
  void statementHashIsTheSignedDecimalFnv1aOfTheUtf8Bytes(String sql, String statementHash) {
    assertEquals(statementHash, DBQueryInfo.statementHash(sql, "postgresql"));
  }

  /** A trace reader must not be able to guess a value that obfuscation removes from the hash. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "SELECT * FROM orders WHERE status = 'INACTIVE' AND id = ?",
        "SELECT * FROM orders WHERE status = 'O''Brien' AND id = ?",
        "SELECT * FROM orders WHERE status = $$PENDING$$ AND id = ?",
        "SELECT * FROM orders WHERE status = 42 AND id = ?",
        "SELECT * FROM orders WHERE status = FALSE AND id = ?"
      })
  void statementHashDoesNotDependOnTheValues(String sql) {
    assertEquals(
        DBQueryInfo.statementHash(
            "SELECT * FROM orders WHERE status = 'ACTIVE' AND id = ?", "postgresql"),
        DBQueryInfo.statementHash(sql, "postgresql"));
  }

  /** Statements whose binds mean something else must not share a hash. */
  static Stream<Arguments> differentStatements() {
    return Stream.of(
        arguments("bound columns", "UPDATE t SET a = ?, b = 1", "UPDATE t SET a = 1, b = ?"),
        arguments(
            "arithmetic operators",
            "UPDATE t SET balance = balance+10 WHERE id = ?",
            "UPDATE t SET balance = balance-10 WHERE id = ?"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("differentStatements")
  void statementHashTellsStatementsApart(String scenario, String sql, String otherSql) {
    assertNotEquals(
        DBQueryInfo.statementHash(sql, "postgresql"),
        DBQueryInfo.statementHash(otherSql, "postgresql"));
  }

  @Test
  void preparedStatementWhoseValuesCantBeToldApartHasNoStatementHash() {
    // a backslash escapes the quote in MySQL, but not in standard SQL
    String sql = "SELECT * FROM orders WHERE note = 'it\\'s' AND id = ?";

    assertNull(DBQueryInfo.ofPreparedStatementWithHash(sql, "mysql"));
  }

  /** Scanning and hashing long SQL would hold up every prepare that misses the cache. */
  @Test
  void preparedStatementLongerThanTheLimitHasNoStatementHash() {
    // 32 Ki characters, the longest SQL with a hash
    String longest =
        String.format("%-32768s", "SELECT * FROM orders WHERE id = ? AND DBQueryInfoTest = 'long'");

    assertNotNull(DBQueryInfo.ofPreparedStatementWithHash(longest, "postgresql"));
    assertNull(DBQueryInfo.ofPreparedStatementWithHash(longest + " ", "postgresql"));
  }

  @Test
  void preparedStatementHashFollowsTheQuotingOfTheDatabase() {
    // an identifier in Postgres, a string in MySQL
    String sql = "SELECT * FROM orders WHERE \"status\" = ? AND DBQueryInfoTest = 1";

    DBQueryInfo postgres = DBQueryInfo.ofPreparedStatementWithHash(sql, "postgresql");
    DBQueryInfo mysql = DBQueryInfo.ofPreparedStatementWithHash(sql, "mysql");

    assertEquals(DBQueryInfo.statementHash(sql, "postgresql"), postgres.getStatementHash());
    assertEquals(DBQueryInfo.statementHash(sql, "mysql"), mysql.getStatementHash());
    assertNotEquals(postgres.getStatementHash(), mysql.getStatementHash());
    assertSame(postgres, DBQueryInfo.ofPreparedStatementWithHash(sql, "postgresql"));
  }

  @Test
  void preparedStatementHashIsComputedOnceFromTheRawSql() {
    String sql = "SELECT * FROM orders WHERE id = 42 AND note = 'DBQueryInfoTest'";

    DBQueryInfo info = DBQueryInfo.ofPreparedStatementWithHash(sql, "postgresql");

    assertNotEquals(sql, info.getSql().toString());
    assertEquals(DBQueryInfo.statementHash(sql, "postgresql"), info.getStatementHash());
    assertSame(info, DBQueryInfo.ofPreparedStatementWithHash(sql, "postgresql"));
    // statements whose comment doesn't carry the hash keep the cached info, without one
    DBQueryInfo withoutHash = DBQueryInfo.ofPreparedStatement(sql);
    assertNull(withoutHash.getStatementHash());
    assertSame(withoutHash.getSql(), info.getSql());
  }
}
