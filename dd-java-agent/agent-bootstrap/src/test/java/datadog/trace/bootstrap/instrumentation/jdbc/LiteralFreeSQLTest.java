package datadog.trace.bootstrap.instrumentation.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class LiteralFreeSQLTest {

  /** In the expected forms, {@code <l>} stands for {@link LiteralFreeSQL#LITERAL}. */
  static Stream<Arguments> literalFreeForms() {
    return Stream.of(
        arguments(
            "string",
            "postgresql",
            "SELECT * FROM t WHERE status = 'ACTIVE' AND id = ?",
            "SELECT * FROM t WHERE status = <l> AND id = ?"),
        arguments("doubled quote", "postgresql", "WHERE name = 'O''Brien'", "WHERE name = <l>"),
        arguments(
            "string prefixes",
            "postgresql",
            "SELECT N'x', X'1F', E'y', _utf8mb4'z'",
            "SELECT N<l>, X<l>, E<l>, _utf8mb4<l>"),
        arguments(
            "numbers, with their sign, after an operator",
            "postgresql",
            "WHERE a = 42 AND b = -1.5e-3 AND c = 0x1F AND d = balance+10",
            "WHERE a = <l> AND b = <l> AND c = <l> AND d = balance+<l>"),
        arguments(
            "signs after a keyword, an opening parenthesis, a comma or an operator",
            "postgresql",
            "SELECT -1, (-5), +2 FROM t WHERE x = - (5) OR y IN (1, -5) AND z = - -1",
            "SELECT <l>, (<l>), <l> FROM t WHERE x =  (<l>) OR y IN (<l>, <l>) AND z =  <l>"),
        arguments("sign right after a keyword", "postgresql", "SELECT-1", "SELECT<l>"),
        arguments(
            "booleans and null",
            "postgresql",
            "WHERE a = TRUE AND b = false AND c IS NOT NULL",
            "WHERE a = <l> AND b = <l> AND c IS NOT <l>"),
        arguments(
            "dollar-quoted strings",
            "postgresql",
            "SELECT $$it's$$, $tag$a$$b$tag$ FROM t WHERE id = $1",
            "SELECT <l>, <l> FROM t WHERE id = $<l>"),
        arguments(
            "comments",
            "postgresql",
            "SELECT /* it's 42 */ a -- 'note' 7\nFROM t",
            "SELECT   a \nFROM t"),
        arguments(
            "nested comments in Postgres",
            "postgresql",
            "SELECT /* a /* 'b */ c' */ 1",
            "SELECT   <l>"),
        arguments(
            "nested comments in SQL Server",
            "sqlserver",
            "SELECT /* a /* 'b */ c' */ 1",
            "SELECT   <l>"),
        arguments(
            "comment ended by the * of a /* in MySQL",
            "mysql",
            "SELECT /* a /*/ 'x */ secret' -- '\nFROM t",
            "SELECT   <l> \nFROM t"),
        arguments(
            "comment ended by the * of a /* in Oracle",
            "oracle",
            "SELECT /* a /*/ 'x */ secret' -- '\nFROM t",
            "SELECT   <l> \nFROM t"),
        arguments(
            "dollar-quoted string with a supplementary letter in its tag",
            "postgresql",
            "SELECT $\uD801\uDC00$Alice Smith$\uD801\uDC00$, ?",
            "SELECT <l>, ?"),
        arguments(
            "dollar-quoted string with a symbol above ASCII in its tag",
            "postgresql",
            "SELECT $\u20AC$Bob Smith$\u20AC$, ?",
            "SELECT <l>, ?"),
        arguments(
            "$ in a Postgres identifier after a symbol above ASCII",
            "postgresql",
            "SELECT a\u20AC$x$ FROM t WHERE b = '$x$ secret' -- '\n",
            "SELECT a\u20AC$x$ FROM t WHERE b = <l> \n"),
        arguments(
            "$ in a Postgres identifier after a supplementary letter",
            "postgresql",
            "SELECT a\uD801\uDC00$x$ FROM t WHERE b = '$x$ secret' -- '\n",
            "SELECT a\uD801\uDC00$x$ FROM t WHERE b = <l> \n"),
        arguments(
            "$ in a Postgres identifier starting with a symbol above ASCII",
            "postgresql",
            "SELECT \u20AC$x$ FROM t WHERE b = '$x$ secret' -- '\n",
            "SELECT \u20AC$x$ FROM t WHERE b = <l> \n"),
        arguments(
            "dollar-quoted string right after a number in Postgres",
            "postgresql",
            "SELECT 5$x$ secret $x$",
            "SELECT <l><l>"),
        // swallowing the first tag in the number would leave "secret" outside the strings
        arguments(
            "dollar-quoted string right after a number, unterminated, in Postgres",
            "postgresql",
            "SELECT 5$x$ secret $x$, $x$",
            null),
        arguments(
            "dollar-quoted string right after a number, unterminated, in another database",
            null,
            "SELECT 5$x$ secret $x$, $x$",
            null),
        arguments(
            "dollar-quoted string after the @ operator in Postgres",
            "postgresql",
            "SELECT x@$t$secret$t$ FROM t",
            "SELECT x@<l> FROM t"),
        arguments(
            "signs before a bind marker",
            "postgresql",
            "UPDATE t SET a = a - ?, b = -?, c = + ?",
            "UPDATE t SET a = a - ?, b = -?, c = + ?"),
        arguments(
            "signs before a bind marker in parentheses",
            "postgresql",
            "UPDATE t SET a = a - (?), b = -( ? + 5)",
            "UPDATE t SET a = a - (?), b = -( ? + <l>)"),
        arguments(
            "carriage return in a MySQL -- comment",
            "mysql",
            "SELECT ? -- \r'\n, 'ACTIVE' -- '\n",
            "SELECT ? \n, <l> \n"),
        arguments(
            "carriage return in a MySQL # comment",
            "mysql",
            "SELECT ? # \r'\n, 'ACTIVE' # '\n",
            "SELECT ? \n, <l> \n"),
        arguments(
            "optimizer hint", "oracle", "SELECT /*+ INDEX(t i) */ a FROM t", "SELECT   a FROM t"),
        arguments(
            "quoted identifier",
            "postgresql",
            "SELECT \"it's\" FROM t WHERE x = 'y'",
            "SELECT \"it's\" FROM t WHERE x = <l>"),
        arguments(
            "backtick-quoted identifier in MySQL",
            "mysql",
            "SELECT `a'b` FROM t WHERE x = 'y'",
            "SELECT `a'b` FROM t WHERE x = <l>"),
        arguments(
            "backtick operator in Postgres",
            "postgresql",
            "SELECT '' ` 'ACTIVE' ` ?",
            "SELECT <l> ` <l> ` ?"),
        arguments(
            "backtick in SQL Server",
            "sqlserver",
            "SELECT '' ` 'ACTIVE' ` ?",
            "SELECT <l> ` <l> ` ?"),
        arguments(
            "backtick in Oracle", "oracle", "SELECT '' ` 'ACTIVE' ` ?", "SELECT <l> ` <l> ` ?"),
        arguments(
            "double-quoted strings in MySQL",
            "mysql",
            "SELECT \"it's\" FROM t WHERE a IN (\"x\", \"y\")",
            "SELECT <l> FROM t WHERE a IN (<l>, <l>)"),
        arguments(
            "double-quoted strings in MariaDB", "mariadb", "WHERE a <> \"x\"", "WHERE a <> <l>"),
        arguments(
            "double-quoted text in another database",
            "h2",
            "SELECT \"a\" FROM t",
            "SELECT <l> FROM t"),
        arguments(
            "comments in MySQL",
            "mysql",
            "SELECT a # it's 42\nFROM t -- note\nWHERE b = c--1",
            "SELECT a \nFROM t \nWHERE b = c-<l>"),
        arguments(
            "# operator in Postgres", "postgresql", "SELECT a # b FROM t", "SELECT a # b FROM t"),
        arguments(
            "temporary table in SQL Server",
            "sqlserver",
            "SELECT * FROM #tmp WHERE id = 5",
            "SELECT * FROM #tmp WHERE id = <l>"),
        arguments(
            "symbols in Oracle identifiers",
            "oracle",
            "SELECT col1 FROM v$session WHERE a#b = ?",
            "SELECT col1 FROM v$session WHERE a#b = ?"),
        arguments(
            "identifiers in SQL Server",
            "sqlserver",
            "SELECT [it's], [a]]b] FROM t WHERE a = 'x'",
            "SELECT [it's], [a]]b] FROM t WHERE a = <l>"),
        arguments(
            "double-quoted text in SQL Server, a string with QUOTED_IDENTIFIER OFF",
            "sqlserver",
            "SELECT a FROM t WHERE b = \"secret\"",
            "SELECT a FROM t WHERE b = <l>"),
        arguments(
            "arrays in Postgres",
            "postgresql",
            "SELECT a[1], ARRAY['x'] FROM t",
            "SELECT a[<l>], ARRAY[<l>] FROM t"),
        arguments(
            "brackets in another database", "h2", "SELECT a[1] FROM t", "SELECT a[<l>] FROM t"),
        arguments("JDBC escape", null, "{call get_order(?)}", "{call get_order(?)}"),
        arguments("backslash in a string", "mysql", "WHERE a = 'it\\'s' OR b = 'x'", null),
        arguments(
            "brackets in MariaDB, an identifier in MSSQL mode",
            "mariadb",
            "SELECT [a'b] FROM t WHERE c = 'secret' AND [d'e] = 1",
            null),
        arguments("backslash in an escape string", "postgresql", "WHERE a = E'\\n'", null),
        arguments("backslash in a MySQL string", "mysql", "WHERE a = \"it\\\"s\"", null),
        arguments("unterminated string", "postgresql", "WHERE a = 'x", null),
        arguments("unterminated comment", "postgresql", "SELECT 1 /* x", null),
        arguments("unterminated dollar-quoted string", "postgresql", "SELECT $$x", null),
        arguments("Oracle alternative quoting", "oracle", "WHERE a = q'[it's]'", null),
        arguments(
            "MySQL executable comment", "mysql", "SELECT /*! STRAIGHT_JOIN */ a FROM t", null),
        arguments("MariaDB executable comment", "mariadb", "SELECT /*M! 'x', */ a FROM t", null),
        arguments("executable comment in another database", null, "SELECT /*! a */ 1", null),
        arguments("# in another database", null, "SELECT a # b FROM t", null),
        arguments("-- without a space in another database", null, "SELECT a--1 FROM t", null),
        arguments("nested comment in another database", null, "SELECT /* a /* b */ 'x' */ 1", null),
        arguments("quote in brackets in another database", null, "SELECT [it's] FROM t", null),
        arguments("escaped ] in another database", null, "SELECT [a]]'b] FROM t", null),
        arguments(
            "carriage return in a SQL Server comment",
            "sqlserver",
            "SELECT ? -- \r'\n, 'ACTIVE' -- '\n",
            null),
        arguments(
            "carriage return in an Oracle comment",
            "oracle",
            "SELECT ? -- \r'\n, 'ACTIVE' -- '\n",
            null),
        arguments(
            "$tag$ after a symbol above ASCII in another database",
            null,
            "SELECT a\u20AC$x$ FROM t WHERE b = '$x$ secret' -- '\n",
            null),
        arguments("$tag$ after @ in another database", null, "SELECT x@$t$secret$t$ FROM t", null),
        arguments("backtick in another database", null, "SELECT '' ` 'ACTIVE' ` ?", null),
        arguments(
            "carriage return in a comment in another database",
            null,
            "SELECT ? -- \r'\n, 'ACTIVE' -- '\n",
            null));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("literalFreeForms")
  void removesTheValuesOrGivesUp(String scenario, String dbType, String sql, String literalFree) {
    assertEquals(
        null == literalFree
            ? null
            : literalFree.replace("<l>", String.valueOf(LiteralFreeSQL.LITERAL)),
        LiteralFreeSQL.of(sql, dbType));
  }

  /** Pairs of statements that differ only by a sign, and whether their forms differ. */
  static Stream<Arguments> signs() {
    return Stream.of(
        arguments("UPDATE t SET balance = balance+10", "UPDATE t SET balance = balance-10", true),
        // after a space, a sign is taken for a sign: these operators are dropped by design
        arguments("SELECT a + 1 FROM t", "SELECT a - 1 FROM t", false),
        arguments("SELECT * FROM t WHERE x = -5", "SELECT * FROM t WHERE x = 5", false),
        arguments("SELECT -1", "SELECT 1", false),
        arguments("SELECT-1", "SELECT+1", false),
        // no value follows the sign of a bind marker
        arguments("UPDATE t SET balance = balance + ?", "UPDATE t SET balance = balance - ?", true),
        arguments("SELECT * FROM t WHERE x = -?", "SELECT * FROM t WHERE x = ?", true),
        arguments("SELECT a + (?) FROM t", "SELECT a - (?) FROM t", true),
        arguments("SELECT a + ( ( ? ) ) FROM t", "SELECT a - ( ( ? ) ) FROM t", true),
        // a value in the parentheses: its sign is still dropped
        arguments("SELECT * FROM t WHERE x = -(5)", "SELECT * FROM t WHERE x = (5)", false),
        // comments before the bind marker
        arguments(
            "UPDATE t SET a = balance + /*note*/ ?", "UPDATE t SET a = balance - /*note*/ ?", true),
        arguments(
            "UPDATE t SET a = balance + -- note\n?", "UPDATE t SET a = balance - -- note\n?", true),
        arguments(
            "UPDATE t SET a = balance + ( /*note*/ ?)",
            "UPDATE t SET a = balance - ( /*note*/ ?)",
            true),
        // a value after the comment: its sign is still dropped
        arguments(
            "SELECT * FROM t WHERE x = -/*note*/5", "SELECT * FROM t WHERE x = /*note*/5", false),
        arguments("UPDATE t SET a = balance + ?::int", "UPDATE t SET a = balance - ?::int", true),
        // after a space, a sign before a function call or a cast is dropped, as before a word:
        // these statements share a form by design
        arguments(
            "UPDATE t SET a = balance + COALESCE(?, 0)",
            "UPDATE t SET a = balance - COALESCE(?, 0)",
            false),
        arguments(
            "UPDATE t SET a = balance + CAST(? AS int)",
            "UPDATE t SET a = balance - CAST(? AS int)",
            false),
        // right after a word, they are operators
        arguments(
            "UPDATE t SET a = balance+COALESCE(?, 0)",
            "UPDATE t SET a = balance-COALESCE(?, 0)",
            true));
  }

  @ParameterizedTest(name = "{0} | {1}")
  @MethodSource("signs")
  void dropsSignsButKeepsOperators(String sql, String otherSql, boolean distinct) {
    assertEquals(
        distinct,
        !LiteralFreeSQL.of(sql, "postgresql").equals(LiteralFreeSQL.of(otherSql, "postgresql")));
  }

  /** Statements that differ only by their values, combined with the other scanner rules. */
  static Stream<Arguments> statementsWithOtherValues() {
    return Stream.of(
        arguments(
            "signs and operators around comments",
            "postgresql",
            "SELECT a + 1 /* 'x' */ - 2 FROM t WHERE b = -3 -- 4\n",
            "SELECT a + 9 /* 'y' */ - 8 FROM t WHERE b = 7 -- 6\n"),
        arguments(
            "signs in parentheses and function calls",
            "postgresql",
            "SELECT (-1), -(2), f(-3, +4), ((5)) - 6",
            "SELECT (7), (8), f(9, 10), ((11)) - 12"),
        arguments(
            "signs and operators around casts",
            "postgresql",
            "SELECT '5'::int - 1, CAST(-2 AS numeric), -3::text",
            "SELECT 'x'::int - 9, CAST(8 AS numeric), 7::text"),
        arguments(
            "strings and dollar-quoted strings in a function call",
            "postgresql",
            "SELECT f('a', $$b$$, $t$c$t$, E'd')",
            "SELECT f('xx', $$y$$, $u$z$u$, E'w')"),
        arguments(
            "values next to signed bind markers",
            "postgresql",
            "UPDATE t SET a = a - ? + 1, b = -? * 2",
            "UPDATE t SET a = a - ? + 3, b = -? * 4"),
        arguments(
            "signs right after keywords",
            "postgresql",
            "SELECT-1 WHERE x BETWEEN-2 AND+3",
            "SELECT+4 WHERE x BETWEEN+5 AND-6"),
        arguments(
            "comment boundaries",
            "postgresql",
            "SELECT 1 /*/ 'a' */ FROM t -- 'b' \r\n",
            "SELECT 2 /*/ 'c' */ FROM t -- 'd' \r\n"),
        arguments(
            "MySQL backtick identifier, double-quoted string and # comment",
            "mysql",
            "SELECT `a` - 1, \"x\" FROM t # 'c'\nWHERE b = -2.5e-3",
            "SELECT `a` - 9, 'y' FROM t # 'd'\nWHERE b = 7"),
        arguments(
            "SQL Server bracketed identifier, double-quoted text and nested comment",
            "sqlserver",
            "SELECT [a] - 1, N'x', \"y\" FROM t /* /* 'z' */ */ WHERE b = -2",
            "SELECT [a] - 9, N'xx', \"yy\" FROM t /* /* 'w' */ */ WHERE b = 8"),
        arguments(
            "Oracle quoted identifier and optimizer hint",
            "oracle",
            "SELECT \"a\" - 1, 'x' FROM t /*+ INDEX(t i) */ WHERE b = -2",
            "SELECT \"a\" - 9, 'y' FROM t /*+ INDEX(t i) */ WHERE b = 3"),
        arguments(
            "double-quoted text and comment in another database",
            null,
            "SELECT a - 1, \"x\" FROM t -- 'c'\nWHERE b = -2",
            "SELECT a - 9, 'y' FROM t -- 'd'\nWHERE b = 7"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("statementsWithOtherValues")
  void changingOnlyTheValuesKeepsTheForm(
      String scenario, String dbType, String sql, String otherSql) {
    String literalFree = LiteralFreeSQL.of(sql, dbType);

    assertNotNull(literalFree);
    assertEquals(literalFree, LiteralFreeSQL.of(otherSql, dbType));
  }

  /** Statements that differ by an operator or identifier that the form keeps. */
  static Stream<Arguments> statementsWithAnotherOperatorOrIdentifier() {
    return Stream.of(
        arguments(
            "operator after a value and a comment",
            "postgresql",
            "SELECT 5 /* c */ - 3",
            "SELECT 5 /* c */ + 3"),
        arguments(
            "operator after a function call", "postgresql", "SELECT f(x) - 1", "SELECT f(x) + 1"),
        arguments("operator after a cast", "postgresql", "SELECT x::int-1", "SELECT x::int+1"),
        arguments(
            "operator after a Postgres quoted identifier",
            "postgresql",
            "SELECT \"a\" - 1",
            "SELECT \"a\" + 1"),
        arguments(
            "operator after a dollar-quoted string",
            "postgresql",
            "SELECT $$a$$ - 1",
            "SELECT $$a$$ + 1"),
        arguments(
            "operator after a MySQL backtick identifier",
            "mysql",
            "SELECT `a` - 1",
            "SELECT `a` + 1"),
        arguments(
            "operator after a SQL Server bracketed identifier",
            "sqlserver",
            "SELECT [a] - 1",
            "SELECT [a] + 1"),
        arguments(
            "operator before a MySQL # comment and a bind marker",
            "mysql",
            "SELECT a - # c\n?",
            "SELECT a + # c\n?"),
        arguments(
            "operator before a SQL Server nested comment and a bind marker",
            "sqlserver",
            "SELECT a - /* /* c */ */ ?",
            "SELECT a + /* /* c */ */ ?"),
        arguments(
            "Postgres quoted identifier",
            "postgresql",
            "SELECT \"a\" FROM t",
            "SELECT \"b\" FROM t"),
        arguments("MySQL backtick identifier", "mysql", "SELECT `a` FROM t", "SELECT `b` FROM t"),
        arguments(
            "SQL Server bracketed identifier",
            "sqlserver",
            "SELECT [a] FROM t",
            "SELECT [b] FROM t"),
        arguments(
            "Oracle quoted identifier", "oracle", "SELECT \"a\" FROM t", "SELECT \"b\" FROM t"),
        arguments(
            "Postgres identifier with a dollar sign",
            "postgresql",
            "SELECT a$x$ FROM t",
            "SELECT a$y$ FROM t"),
        arguments("Postgres # and & operators", "postgresql", "SELECT a # b", "SELECT a & b"),
        arguments("bind marker and literal", "postgresql", "SELECT ?", "SELECT 1"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("statementsWithAnotherOperatorOrIdentifier")
  void changingAKeptOperatorOrIdentifierChangesTheForm(
      String scenario, String dbType, String sql, String otherSql) {
    String literalFree = LiteralFreeSQL.of(sql, dbType);
    String otherLiteralFree = LiteralFreeSQL.of(otherSql, dbType);

    assertNotNull(literalFree);
    assertNotNull(otherLiteralFree);
    assertNotEquals(literalFree, otherLiteralFree);
  }

  /** Ambiguous constructs combined with operators, comments, casts and function calls. */
  static Stream<Arguments> ambiguousStatements() {
    return Stream.of(
        arguments("unterminated dollar-quoted string in a call", "postgresql", "SELECT f($$a)"),
        arguments(
            "MySQL executable comment before a bind marker", "mysql", "SELECT a - /*!50000 1*/ ?"),
        arguments(
            "Oracle alternative quoting after an operator", "oracle", "SELECT a || q'[it's]'"),
        arguments(
            "carriage return in a SQL Server comment before a bind marker",
            "sqlserver",
            "SELECT a - -- c\r? FROM t"),
        arguments("-- right after an operator in another database", null, "SELECT a --1"),
        arguments(
            "nested comment after a sign in another database",
            null,
            "SELECT - /* a /* b */ 'x' */ 1"),
        arguments("quote in brackets in a call in another database", null, "SELECT f([a'b])"),
        arguments("backslash in a Postgres escape string cast", "postgresql", "SELECT E'\\x'::int"),
        arguments("brackets in a MySQL cast", "mysql", "SELECT CAST([a] AS int)"),
        arguments("backtick in a call in another database", null, "SELECT f(`a`)"),
        arguments(
            "unterminated Postgres quoted identifier in a cast", "postgresql", "SELECT x::\"int"),
        arguments("unterminated SQL Server bracketed identifier", "sqlserver", "SELECT [a FROM t"),
        arguments("backslash in a MySQL backtick identifier", "mysql", "SELECT `a\\b`"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("ambiguousStatements")
  void ambiguousSyntaxHasNoForm(String scenario, String dbType, String sql) {
    assertNull(LiteralFreeSQL.of(sql, dbType));
  }

  @Test
  void followsSqlServerRulesForJtdsSqlServerConnections() {
    DBInfo dbInfo = new DBInfo.Builder().type("jtds").subtype("sqlserver").build();

    assertEquals(
        "SELECT * FROM #tmp WHERE id = " + LiteralFreeSQL.LITERAL,
        LiteralFreeSQL.of("SELECT * FROM #tmp WHERE id = 5", LiteralFreeSQL.dbType(dbInfo)));
  }

  /**
   * An operator or bracket used to rescan the rest of the line, which took quadratic time on long
   * expressions. The timeout is far above the time a linear scan takes.
   */
  static Stream<Arguments> longExpressions() {
    return Stream.of(
        arguments(
            "postgresql",
            "SELECT a" + repeat(" # a", 100_000) + " FROM t",
            "SELECT a" + repeat(" # a", 100_000) + " FROM t"),
        arguments(
            "h2",
            "SELECT a" + repeat("[1", 100_000) + "] FROM t",
            "SELECT a" + repeat("[" + LiteralFreeSQL.LITERAL, 100_000) + "] FROM t"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("longExpressions")
  @Timeout(value = 10, unit = TimeUnit.SECONDS)
  void scansLongExpressionsOnce(String dbType, String sql, String literalFree) {
    assertEquals(literalFree, LiteralFreeSQL.of(sql, dbType));
  }

  private static String repeat(String text, int times) {
    StringBuilder sb = new StringBuilder(text.length() * times);
    for (int i = 0; i < times; i++) {
      sb.append(text);
    }
    return sb.toString();
  }
}
