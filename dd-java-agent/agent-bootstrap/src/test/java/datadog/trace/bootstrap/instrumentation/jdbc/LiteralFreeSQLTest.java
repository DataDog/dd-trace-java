package datadog.trace.bootstrap.instrumentation.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class LiteralFreeSQLTest {

  static Stream<Arguments> literalFreeForms() {
    return Stream.of(
        arguments(
            "string",
            "SELECT * FROM t WHERE status = 'ACTIVE' AND id = ?",
            "SELECT * FROM t WHERE status = ? AND id = ?"),
        arguments("doubled quote", "WHERE name = 'O''Brien'", "WHERE name = ?"),
        arguments(
            "string prefixes",
            "SELECT N'x', X'1F', E'y', _utf8mb4'z'",
            "SELECT N?, X?, E?, _utf8mb4?"),
        arguments(
            "numbers",
            "WHERE a = 42 AND b = -1.5e-3 AND c = 0x1F AND d = e-5",
            "WHERE a = ? AND b = ? AND c = ? AND d = e?"),
        arguments(
            "booleans and null",
            "WHERE a = TRUE AND b = false AND c IS NOT NULL",
            "WHERE a = ? AND b = ? AND c IS NOT ?"),
        arguments(
            "dollar-quoted strings",
            "SELECT $$it's$$, $tag$a$$b$tag$ FROM t WHERE id = $1",
            "SELECT ?, ? FROM t WHERE id = $?"),
        arguments("double-quoted string after =", "WHERE status = \"ACTIVE\"", "WHERE status = ?"),
        arguments("comments", "SELECT /* it's 42 */ a -- 'note' 7\nFROM t", "SELECT   a \nFROM t"),
        arguments(
            "quoted identifiers",
            "SELECT \"it's\", `a'b` FROM t WHERE x = 'y'",
            "SELECT \"it's\", `a'b` FROM t WHERE x = ?"),
        arguments(
            "digits and symbols in identifiers",
            "SELECT col1 FROM v$session JOIN #tmp ON a#b = @p1",
            "SELECT col1 FROM v$session JOIN #tmp ON a#b = @p1"),
        arguments("array subscript", "SELECT a[1] FROM t", "SELECT a[?] FROM t"),
        arguments("JDBC escape", "{call get_order(?)}", "{call get_order(?)}"),
        arguments("backslash in a string", "WHERE a = 'it\\'s' OR b = 'x'", null),
        arguments("backslash in an escape string", "WHERE a = E'\\n'", null),
        arguments("backslash in a double-quoted string", "WHERE a = \"it\\\"s\"", null),
        arguments("unterminated string", "WHERE a = 'x", null),
        arguments("unterminated comment", "SELECT 1 /* x", null),
        arguments("nested comment", "SELECT /* a /* b */ 'x' */ 1", null),
        arguments("unterminated dollar-quoted string", "SELECT $$x", null),
        arguments("Oracle alternative quoting", "WHERE a = q'[it's]'", null),
        arguments("quote in brackets", "SELECT [it's] FROM t WHERE a = 'x'", null),
        arguments("quote after # on the line", "SELECT 1 # it's\nFROM t WHERE a = 'x'", null));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("literalFreeForms")
  void removesTheValuesOrGivesUp(String scenario, String sql, String literalFree) {
    assertEquals(literalFree, LiteralFreeSQL.of(sql));
  }
}
