package datadog.trace.bootstrap.instrumentation.dbm;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activeSpan;

import datadog.trace.api.internal.VisibleForTesting;
import datadog.trace.util.SubSequence;

public class SQLCommenter {
  // SQL-specific constants, rest defined in SharedDBCommenter
  private static final char SPACE = ' ';
  private static final String OPEN_COMMENT = "/*";
  private static final int OPEN_COMMENT_LEN = OPEN_COMMENT.length();
  private static final String CLOSE_COMMENT = "*/";

  // Size estimation for StringBuilder pre-allocation
  private static final int SPACE_CHARS = 2; // Leading and trailing spaces
  private static final int COMMENT_DELIMITERS = 4; // "/*" + "*/"
  private static final int BUFFER_EXTRA = 4;
  private static final int SQL_COMMENT_OVERHEAD = SPACE_CHARS + COMMENT_DELIMITERS + BUFFER_EXTRA;

  /**
   * Returns the first whitespace-delimited word of {@code sql} as a zero-copy {@link SubSequence}
   * -- avoiding a substring allocation on every {@link #inject} call, since the callers only need
   * to {@code startsWith}/{@code equalsIgnoreCase} it.
   *
   * <p><b>Transient view -- do not retain.</b> The returned {@code SubSequence} references the
   * entire {@code sql} string, so holding onto it keeps the whole query reachable (a memory hazard
   * for large SQL). Consume it in place and discard; if the value must be retained, call {@link
   * SubSequence#toString()} to detach a standalone copy.
   */
  @VisibleForTesting
  public static SubSequence getFirstWord(String sql) {
    int beginIndex = 0;
    while (beginIndex < sql.length() && Character.isWhitespace(sql.charAt(beginIndex))) {
      beginIndex++;
    }
    int endIndex = beginIndex;
    while (endIndex < sql.length() && !Character.isWhitespace(sql.charAt(endIndex))) {
      endIndex++;
    }
    return SubSequence.of(sql, beginIndex, endIndex);
  }

  public static String inject(
      String sql,
      String dbService,
      String dbType,
      String hostname,
      String dbName,
      String traceParent,
      boolean preferAppend) {
    return inject(sql, dbService, dbType, hostname, dbName, traceParent, null, preferAppend);
  }

  /**
   * @param statementHash the {@code DBQueryInfo.statementHash} of {@code sql}, for prepared
   *     statements, or {@code null}
   */
  public static String inject(
      String sql,
      String dbService,
      String dbType,
      String hostname,
      String dbName,
      String traceParent,
      String statementHash,
      boolean preferAppend) {
    if (sql == null || sql.isEmpty()) {
      return sql;
    }
    boolean appendComment = preferAppend;
    if (dbType != null) {
      final SubSequence firstWord = getFirstWord(sql);

      // The Postgres JDBC parser doesn't allow SQL comments anywhere in a JDBC
      // callable statements
      // https://github.com/pgjdbc/pgjdbc/blob/master/pgjdbc/src/main/java/org/postgresql/core/Parser.java#L1038
      // TODO: Could we inject the comment after the JDBC has been converted to
      // standard SQL?
      if (firstWord.startsWith("{") && dbType.startsWith("postgres")) {
        return sql;
      }

      // MySQL and SQL Server require JDBC escape calls to start with '{', before any comment.
      if (firstWord.startsWith("{") && ("mysql".equals(dbType) || "sqlserver".equals(dbType))) {
        appendComment = true;
      }

      // Both Postgres and MySQL are unhappy with anything before CALL in a stored
      // procedure invocation, but they seem ok with it after so we force append mode
      if (firstWord.equalsIgnoreCase("call")) {
        appendComment = true;
      }

      // Append the comment in the case of a pg_hint_plan extension
      if (dbType.startsWith("postgres") && sql.contains("/*+")) {
        appendComment = true;
      }
    }
    // an appended comment goes before the semicolon that ends the statement
    final int closingSemicolonIndex = indexOfClosingSemicolon(sql);
    final int statementEnd =
        appendComment && closingSemicolonIndex > -1 ? closingSemicolonIndex : sql.length();
    if (hasDDComment(sql, appendComment, statementEnd)) {
      return sql;
    }

    String commentContent =
        SharedDBCommenter.buildComment(
            dbService, dbType, hostname, dbName, traceParent, activeSpan(), statementHash);

    if (commentContent == null) {
      return sql;
    }

    // SQL-specific wrapping with /* */
    StringBuilder sb =
        new StringBuilder(sql.length() + commentContent.length() + SQL_COMMENT_OVERHEAD);
    if (appendComment) {
      sb.append(sql, 0, statementEnd);
      sb.append(SPACE);
    }

    sb.append(OPEN_COMMENT);
    sb.append(commentContent);
    sb.append(CLOSE_COMMENT);
    if (!appendComment) {
      sb.append(SPACE);
      sb.append(sql);
    }

    if (appendComment && closingSemicolonIndex > -1) {
      sb.append(';');
    }

    return sb.toString();
  }

  /**
   * @param statementEnd in append mode, the end of the statement, before its closing semicolon
   */
  private static boolean hasDDComment(String sql, boolean appendComment, int statementEnd) {
    int startIdx;
    int endIdx;
    if (appendComment) {
      int end = statementEnd;
      while (end > 0 && Character.isWhitespace(sql.charAt(end - 1))) {
        end--;
      }
      endIdx = end - CLOSE_COMMENT.length();
      if (endIdx < 0 || !sql.startsWith(CLOSE_COMMENT, endIdx)) {
        return false;
      }
      startIdx = sql.lastIndexOf(OPEN_COMMENT, endIdx - 1);
    } else {
      if (!sql.startsWith(OPEN_COMMENT)) {
        return false;
      }
      startIdx = sql.indexOf(OPEN_COMMENT);
      endIdx = sql.indexOf(CLOSE_COMMENT);
    }
    if (startIdx != -1 && endIdx != -1 && endIdx > startIdx) {
      // Check the comment body in place -- no substring of the comment region.
      return SharedDBCommenter.containsSqlTraceComment(sql, startIdx + OPEN_COMMENT_LEN, endIdx);
    }
    return false;
  }

  /**
   * @param query SQL query
   * @return index of the semicolon that ends the query, or -1 if none
   */
  private static int indexOfClosingSemicolon(String query) {
    for (int i = query.length() - 1; i >= 0; i--) {
      char c = query.charAt(i);
      if (c == ';') {
        return i;
      } else if (Character.isWhitespace(c)) {
        continue;
      }

      break;
    }

    return -1;
  }
}
