package datadog.trace.bootstrap.instrumentation.jdbc;

import java.util.Locale;

/**
 * Removes inline values from SQL before statement hashing. String, numeric, boolean and {@code
 * NULL} literals become {@link #LITERAL}; comments are removed. Bind markers remain {@code ?},
 * distinct from redacted literals.
 *
 * <p>The database type determines quoting and comment rules. Double-quoted text is redacted for
 * MySQL, MariaDB, SQL Server and unknown types because it can be a string literal. Identifiers are
 * retained where their syntax is unambiguous in the selected dialect. Conservative redaction can
 * give different statements the same form, but the form must never keep an inline value.
 *
 * <p>The scanner drops {@code +} and {@code -} when it treats them as unary signs. It keeps them as
 * operators after a value, a quoted identifier, {@code ?}, {@code )} or {@code ]}, or immediately
 * after a word outside {@code OPERAND_KEYWORDS}. Thus {@code balance+10} retains its operator,
 * while {@code a + 1} and {@code a - 1} share a form, as do {@code balance + COALESCE(?, 0)} and
 * {@code balance - COALESCE(?, 0)}. Signs before bind markers are always kept, including when
 * whitespace, comments or opening parentheses precede the marker.
 *
 * <p>The scanner returns {@code null} for constructs it cannot redact safely:
 *
 * <ul>
 *   <li>All dialects: a backslash in single- or double-quoted text or a MySQL/MariaDB backtick
 *       identifier, an unterminated quote, bracketed identifier, dollar-quoted string or comment,
 *       or Oracle {@code q'...'} or {@code nq'...'} quoting.
 *   <li>SQL Server, Oracle and unknown types: a carriage return not followed by a line feed in a
 *       line comment. MySQL and MariaDB comments end at a line feed; Postgres comments end at
 *       either a carriage return or a line feed.
 *   <li>MySQL and MariaDB: executable comments starting with {@code /*!} or {@code /*M!}, and
 *       {@code [}, which can quote an identifier in MariaDB's MSSQL mode.
 *   <li>Unknown types: executable MySQL comments, {@code #}, {@code --} not followed by a space or
 *       control character, nested block comments, quotes, dollar signs or block comments inside
 *       {@code [...]}, escaped {@code ]}, {@code $tag$} immediately after {@code @} or a character
 *       above ASCII, and backticks. These constructs have different quoting or comment meanings
 *       across dialects.
 * </ul>
 */
public final class LiteralFreeSQL {

  /** Replaces a literal, distinct from the {@code ?} of a bind marker. SQL text has no NUL. */
  public static final char LITERAL = '\0';

  /**
   * The words after which a {@code +} or {@code -} is a sign, even right after the word, each
   * between spaces.
   */
  private static final String OPERAND_KEYWORDS =
      " ALL AND ANY AT BETWEEN BOTH BY CALL CASE DEFAULT DISTINCT DIV DO ELSE ELSEIF ELSIF END"
          + " ESCAPE EXEC EXECUTE EXISTS FETCH FIRST FOR FROM GLOB HAVING IF ILIKE IN INCREMENT"
          + " INTERVAL IS LEADING LIKE LIMIT MATCH MAXVALUE MINVALUE MOD NEXT NOT OFFSET ON OR PRINT"
          + " PRIOR QUALIFY REGEXP RETURN RETURNING RLIKE SELECT SET SIMILAR SOME START THEN TO TOP"
          + " TRAILING UNTIL USING VALUE VALUES WHEN WHERE WHILE WITH XOR ";

  enum Dialect {
    /**
     * MySQL and MariaDB: {@code "..."} is a string, {@code `...`} an identifier, and {@code #}
     * starts a comment.
     */
    MYSQL,
    /** {@code "..."} is an identifier, {@code $tag$...$tag$} a string, comments nest. */
    POSTGRES,
    /**
     * {@code [...]} is an identifier, comments nest. {@code "..."} is redacted: it is a string when
     * QUOTED_IDENTIFIER is OFF.
     */
    SQLSERVER,
    /** {@code "..."} is an identifier. */
    ORACLE,
    /** Any of the above. */
    OTHER;

    static Dialect of(String dbType) {
      if (null == dbType) {
        return OTHER;
      }
      switch (dbType) {
        case "mysql":
        case "mariadb":
          return MYSQL;
        case "postgresql":
        case "edb":
          return POSTGRES;
        case "sqlserver":
          return SQLSERVER;
        case "oracle":
          return ORACLE;
        default:
          return OTHER;
      }
    }
  }

  private LiteralFreeSQL() {}

  /**
   * @return the database type whose quoting rules apply to the connection: jTDS connects to SQL
   *     Server or Sybase
   */
  public static String dbType(DBInfo dbInfo) {
    return "jtds".equals(dbInfo.getType()) && "sqlserver".equals(dbInfo.getSubtype())
        ? "sqlserver"
        : dbInfo.getType();
  }

  /**
   * @param dbType the {@link #dbType(DBInfo) database type} of the connection
   * @return {@code sql} without its values, or {@code null} when the values can't be told apart
   */
  public static String of(String sql, String dbType) {
    return of(sql, Dialect.of(dbType));
  }

  static String of(String sql, Dialect dialect) {
    final int length = sql.length();
    final StringBuilder out = new StringBuilder(length);
    // in another database, inside a "[" that could open a SQL Server identifier
    boolean inBrackets = false;
    // the last token, before any space or comment, is a value or ends like one: a + or - is an
    // operator
    boolean afterValue = false;
    // the start and end of the last token when it is a word: a + or - right after it can be an
    // operator
    int wordStart = -1;
    int wordEnd = -1;
    int i = 0;
    while (i < length) {
      final char c = sql.charAt(i);
      final char next = i + 1 < length ? sql.charAt(i + 1) : 0;
      if (inBrackets
          && (c == '\'' || c == '"' || c == '`' || c == '$' || isBlockComment(c, next))) {
        return null;
      }
      int end;
      // whether the token is a value or ends like one, unless it is a space or comment
      boolean value = true;
      if (c == '\'' || c == '"' || (c == '`' && dialect == Dialect.MYSQL)) {
        end = endOfQuoted(sql, i);
        if (end < 0) {
          return null;
        }
        // SQL Server reads "..." as a string with QUOTED_IDENTIFIER OFF, which a session can set.
        if (c == '\''
            || (c == '"'
                && (dialect == Dialect.MYSQL
                    || dialect == Dialect.SQLSERVER
                    || dialect == Dialect.OTHER))) {
          out.append(LITERAL);
        } else {
          out.append(sql, i, end);
        }
      } else if (c == '`' && dialect == Dialect.OTHER) {
        // an identifier quote in MySQL, an operator character in Postgres
        return null;
      } else if (c == '[' && dialect == Dialect.SQLSERVER) {
        end = endOfBracketed(sql, i);
        if (end < 0) {
          return null;
        }
        out.append(sql, i, end);
      } else if ((c == '-' && next == '-' && isLineComment(sql, i + 2, dialect))
          || (c == '#' && dialect == Dialect.MYSQL)) {
        end = endOfLineComment(sql, i, dialect);
        if (end < 0) {
          return null;
        }
        i = end;
        continue;
      } else if (c == '-' && next == '-' && dialect == Dialect.OTHER) {
        // a comment, or two minus signs in MySQL
        return null;
      } else if (c == '#' && dialect == Dialect.OTHER) {
        // a comment in MySQL, an identifier or operator elsewhere
        return null;
      } else if (isBlockComment(c, next)) {
        end = endOfBlockComment(sql, i, dialect);
        if (end < 0) {
          return null;
        }
        out.append(' ');
        i = end;
        continue;
      } else if ((c == '+' || c == '-')
          && !afterValue
          && (wordEnd != i || isOperandKeyword(sql, wordStart, wordEnd))
          && !isBeforeBindMarker(sql, i + 1, dialect)) {
        // a sign, dropped: an operator can follow it, but not a value
        i++;
        wordEnd = -1;
        continue;
      } else if (Character.isDigit(c) && (dialect != Dialect.POSTGRES || c < 128)) {
        end = endOfNumber(sql, i, dialect);
        out.append(LITERAL);
      } else if (isIdentifierStart(c) || (dialect == Dialect.POSTGRES && c >= 128)) {
        end = i + 1;
        // Postgres takes any character above ASCII in identifiers, like a "$tag$" would
        while (end < length
            && (isIdentifierPart(sql.charAt(end), dialect)
                || (dialect == Dialect.POSTGRES && sql.charAt(end) >= 128))) {
          end++;
        }
        if (end < length && sql.charAt(end) == '\'' && isOracleQuotePrefix(sql, i, end)) {
          return null;
        }
        if (isValueKeyword(sql, i, end)) {
          out.append(LITERAL);
        } else {
          out.append(sql, i, end);
          wordStart = i;
          wordEnd = end;
          value = false;
        }
      } else if (c == '$'
          && (dialect == Dialect.POSTGRES || dialect == Dialect.OTHER)
          && endOfDollarTag(sql, i) > i) {
        if (dialect == Dialect.OTHER
            && i > 0
            && (sql.charAt(i - 1) == '@' || sql.charAt(i - 1) >= 128)) {
          // part of an identifier in Postgres (above ASCII) or Sybase ("@"), a string in the other
          return null;
        }
        final String tag = sql.substring(i, endOfDollarTag(sql, i));
        final int close = sql.indexOf(tag, i + tag.length());
        if (close < 0) {
          return null;
        }
        end = close + tag.length();
        out.append(LITERAL);
      } else if (c == '[' && dialect == Dialect.MYSQL) {
        // an identifier in the MSSQL mode of MariaDB, which can hold a quote
        return null;
      } else {
        if (dialect == Dialect.OTHER && c == '[') {
          inBrackets = true;
        } else if (dialect == Dialect.OTHER && c == ']') {
          if (inBrackets && next == ']') {
            // an escaped "]" in a SQL Server identifier
            return null;
          }
          inBrackets = false;
        }
        end = i + 1;
        out.append(c);
        if (Character.isWhitespace(c)) {
          i = end;
          continue;
        }
        value = c == '?' || c == ')' || c == ']';
      }
      afterValue = value;
      if (wordEnd != end) {
        wordEnd = -1;
      }
      i = end;
    }
    return out.toString();
  }

  private static boolean isOperandKeyword(String sql, int start, int end) {
    return OPERAND_KEYWORDS.contains(
        " " + sql.substring(start, end).toUpperCase(Locale.ROOT) + " ");
  }

  /**
   * Whether a bind marker follows, possibly after whitespace, comments or opening parentheses, like
   * in {@code ?}, {@code (?)} or {@code ( ? )}. The scan stops at the first other token, so the
   * lookaheads of successive signs don't overlap.
   */
  private static boolean isBeforeBindMarker(String sql, int start, Dialect dialect) {
    int i = start;
    while (i >= 0 && i < sql.length()) {
      final char c = sql.charAt(i);
      final char next = i + 1 < sql.length() ? sql.charAt(i + 1) : 0;
      if (Character.isWhitespace(c) || c == '(') {
        i++;
      } else if (isBlockComment(c, next)) {
        // -1 when the comment can't be dropped, which also fails the main scan
        i = endOfBlockComment(sql, i, dialect);
      } else if ((c == '-' && next == '-' && isLineComment(sql, i + 2, dialect))
          || (c == '#' && dialect == Dialect.MYSQL)) {
        i = endOfLineComment(sql, i, dialect);
      } else {
        return c == '?';
      }
    }
    return false;
  }

  private static boolean isBlockComment(char c, char next) {
    return c == '/' && next == '*';
  }

  /** MySQL needs a space or control character after {@code --}. */
  private static boolean isLineComment(String sql, int afterDashes, Dialect dialect) {
    return (dialect != Dialect.MYSQL && dialect != Dialect.OTHER)
        || afterDashes >= sql.length()
        || sql.charAt(afterDashes) <= ' ';
  }

  /** The index after the closing quote, with doubled quotes inside, or -1. */
  private static int endOfQuoted(String sql, int open) {
    final char quote = sql.charAt(open);
    for (int i = open + 1; i < sql.length(); i++) {
      final char c = sql.charAt(i);
      if (c == '\\') {
        return -1;
      }
      if (c == quote) {
        if (i + 1 < sql.length() && sql.charAt(i + 1) == quote) {
          i++;
        } else {
          return i + 1;
        }
      }
    }
    return -1;
  }

  /** The index after the {@code ]} of a SQL Server identifier, with {@code ]]} inside, or -1. */
  private static int endOfBracketed(String sql, int open) {
    for (int i = open + 1; i < sql.length(); i++) {
      if (sql.charAt(i) == ']') {
        if (i + 1 < sql.length() && sql.charAt(i + 1) == ']') {
          i++;
        } else {
          return i + 1;
        }
      }
    }
    return -1;
  }

  /**
   * The index after the end of the comment opening at {@code open}, or -1 when it isn't closed or
   * can't be dropped.
   */
  private static int endOfBlockComment(String sql, int open, Dialect dialect) {
    if (dialect == Dialect.MYSQL || dialect == Dialect.OTHER) {
      // MySQL and MariaDB run the content of these comments
      if (sql.startsWith("!", open + 2) || sql.startsWith("M!", open + 2)) {
        return -1;
      }
    }
    int depth = 1;
    int i = open + 2;
    while (i + 1 < sql.length()) {
      final char c = sql.charAt(i);
      final char next = sql.charAt(i + 1);
      if (c == '*' && next == '/') {
        if (--depth == 0) {
          return i + 2;
        }
        i += 2;
      } else if (isBlockComment(c, next)) {
        if (dialect == Dialect.OTHER) {
          // nested in Postgres and SQL Server, not in MySQL and Oracle
          return -1;
        }
        if (dialect == Dialect.POSTGRES || dialect == Dialect.SQLSERVER) {
          depth++;
          i += 2;
        } else {
          // the "*" can start the end of the comment, like in "/*/"
          i++;
        }
      } else {
        i++;
      }
    }
    return -1;
  }

  /**
   * The index after the {@code $tag$} (or {@code $$}) at {@code dollar}, or {@code dollar} when
   * there is none, like for {@code $1}.
   */
  private static int endOfDollarTag(String sql, int dollar) {
    int i = dollar + 1;
    // Postgres takes any character above ASCII, like each half of a surrogate pair
    if (i < sql.length() && (isIdentifierStart(sql.charAt(i)) || sql.charAt(i) >= 128)) {
      while (i < sql.length()
          && (Character.isLetterOrDigit(sql.charAt(i))
              || sql.charAt(i) == '_'
              || sql.charAt(i) >= 128)) {
        i++;
      }
    }
    return i < sql.length() && sql.charAt(i) == '$' ? i + 1 : dollar;
  }

  private static int endOfNumber(String sql, int start, Dialect dialect) {
    int i = start;
    while (i < sql.length()) {
      final char c = sql.charAt(i);
      if ((c == 'e' || c == 'E')
          && i + 2 < sql.length()
          && (sql.charAt(i + 1) == '-' || sql.charAt(i + 1) == '+')
          && Character.isDigit(sql.charAt(i + 2))) {
        i += 2;
      } else if ((!isIdentifierPart(c, dialect) && c != '.')
          // the start of a "$tag$" string in Postgres, which a number doesn't swallow
          || (c == '$' && (dialect == Dialect.POSTGRES || dialect == Dialect.OTHER))) {
        break;
      }
      i++;
    }
    return i;
  }

  /**
   * The index of the line break that ends the line comment at {@code start}, or -1 when it isn't
   * known where the database ends it.
   */
  private static int endOfLineComment(String sql, int start, Dialect dialect) {
    if (dialect == Dialect.MYSQL) {
      final int lineFeed = sql.indexOf('\n', start);
      return lineFeed < 0 ? sql.length() : lineFeed;
    }
    int i = start;
    while (i < sql.length() && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') {
      i++;
    }
    if (dialect != Dialect.POSTGRES
        && i + 1 < sql.length()
        && sql.charAt(i) == '\r'
        && sql.charAt(i + 1) != '\n') {
      return -1;
    }
    return i;
  }

  private static boolean isOracleQuotePrefix(String sql, int start, int end) {
    final int length = end - start;
    return (length == 1 && (sql.charAt(start) | ' ') == 'q')
        || (length == 2
            && (sql.charAt(start) | ' ') == 'n'
            && (sql.charAt(start + 1) | ' ') == 'q');
  }

  private static boolean isValueKeyword(String sql, int start, int end) {
    final int length = end - start;
    return (length == 4
            && (sql.regionMatches(true, start, "true", 0, 4)
                || sql.regionMatches(true, start, "null", 0, 4)))
        || (length == 5 && sql.regionMatches(true, start, "false", 0, 5));
  }

  private static boolean isIdentifierStart(char c) {
    return Character.isLetter(c) || c == '_';
  }

  private static boolean isIdentifierPart(char c, Dialect dialect) {
    return Character.isLetterOrDigit(c)
        || c == '_'
        || c == '$'
        // an operator in Postgres, which can come right before a "$tag$" string
        || (c == '@' && dialect != Dialect.POSTGRES && dialect != Dialect.OTHER)
        || (c == '#' && (dialect == Dialect.SQLSERVER || dialect == Dialect.ORACLE));
  }
}
