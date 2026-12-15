package datadog.trace.bootstrap.instrumentation.jdbc;

/**
 * Removes the values from SQL text, so that a hash of the result reveals nothing that SQL
 * obfuscation removes: the string, numeric, boolean and {@code NULL} literals become {@code ?}, and
 * the comments are dropped. The rest of the text, including the quoted identifiers, is kept, so
 * that statements with a different shape keep a different form.
 *
 * <p>It doesn't know the SQL dialect, so it gives up, returning {@code null}, when a construct
 * could hide a literal in one of the dialects: a backslash in quoted text (an escape in MySQL and
 * in Postgres {@code E'...'} strings, but not in standard SQL), an unterminated quote or comment, a
 * nested block comment (Postgres), an Oracle {@code q'...'} string, or a quote in a {@code [...]}
 * (an identifier in SQL Server, an array subscript elsewhere) or after a {@code #} on the same line
 * (a comment in MySQL, an identifier or operator elsewhere).
 */
public final class LiteralFreeSQL {

  private LiteralFreeSQL() {}

  /**
   * @return {@code sql} without its values, or {@code null} when the literals can't be told apart
   */
  public static String of(String sql) {
    final int length = sql.length();
    final StringBuilder out = new StringBuilder(length);
    int i = 0;
    while (i < length) {
      final char c = sql.charAt(i);
      final char next = i + 1 < length ? sql.charAt(i + 1) : 0;
      int end;
      if (c == '\'') {
        end = endOfQuoted(sql, i);
        if (end < 0) {
          return null;
        }
        out.append('?');
      } else if (c == '"' || c == '`') {
        end = endOfQuoted(sql, i);
        if (end < 0) {
          return null;
        }
        if (c == '"' && lastNonWhitespace(out) == '=') {
          // MySQL strings can be double-quoted, and obfuscation removes them after an "="
          out.append('?');
        } else {
          out.append(sql, i, end);
        }
      } else if (c == '-' && next == '-') {
        end = endOfLine(sql, i);
      } else if (c == '/' && next == '*') {
        final int close = sql.indexOf("*/", i + 2);
        final int nested = sql.indexOf("/*", i + 2);
        if (close < 0 || (nested >= 0 && nested < close)) {
          return null;
        }
        end = close + 2;
        out.append(' ');
      } else if (Character.isDigit(c)) {
        end = endOfNumber(sql, i);
        // a sign right before the number is part of the literal
        if (i > 0 && (sql.charAt(i - 1) == '-' || sql.charAt(i - 1) == '+')) {
          out.setLength(out.length() - 1);
        }
        out.append('?');
      } else if (isIdentifierStart(c)) {
        end = i + 1;
        while (end < length && isIdentifierPart(sql.charAt(end))) {
          end++;
        }
        if (end < length && sql.charAt(end) == '\'' && isOracleQuotePrefix(sql, i, end)) {
          return null;
        }
        if (isValueKeyword(sql, i, end)) {
          out.append('?');
        } else {
          out.append(sql, i, end);
        }
      } else if (c == '$' && endOfDollarTag(sql, i) > i) {
        // a Postgres dollar-quoted string
        final String tag = sql.substring(i, endOfDollarTag(sql, i));
        final int close = sql.indexOf(tag, i + tag.length());
        if (close < 0) {
          return null;
        }
        end = close + tag.length();
        out.append('?');
      } else {
        if ((c == '[' && hasQuoteOrComment(sql, i, sql.indexOf(']', i)))
            || (c == '#' && hasQuoteOrComment(sql, i, endOfLine(sql, i)))) {
          return null;
        }
        end = i + 1;
        out.append(c);
      }
      i = end;
    }
    return out.toString();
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

  /**
   * The index after the {@code $tag$} (or {@code $$}) at {@code dollar}, or {@code dollar} when
   * there is none, like for {@code $1}.
   */
  private static int endOfDollarTag(String sql, int dollar) {
    int i = dollar + 1;
    if (i < sql.length() && isIdentifierStart(sql.charAt(i))) {
      while (i < sql.length()
          && (Character.isLetterOrDigit(sql.charAt(i)) || sql.charAt(i) == '_')) {
        i++;
      }
    }
    return i < sql.length() && sql.charAt(i) == '$' ? i + 1 : dollar;
  }

  private static int endOfNumber(String sql, int start) {
    int i = start;
    while (i < sql.length()) {
      final char c = sql.charAt(i);
      if ((c == 'e' || c == 'E')
          && i + 2 < sql.length()
          && (sql.charAt(i + 1) == '-' || sql.charAt(i + 1) == '+')
          && Character.isDigit(sql.charAt(i + 2))) {
        i += 2;
      } else if (!isIdentifierPart(c) && c != '.') {
        break;
      }
      i++;
    }
    return i;
  }

  private static int endOfLine(String sql, int start) {
    int i = start;
    while (i < sql.length() && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') {
      i++;
    }
    return i;
  }

  private static boolean hasQuoteOrComment(String sql, int from, int to) {
    for (int i = from; i < to; i++) {
      final char c = sql.charAt(i);
      if (c == '\'' || c == '"' || c == '`' || c == '$') {
        return true;
      }
      if (c == '/' && i + 1 < to && sql.charAt(i + 1) == '*') {
        return true;
      }
    }
    return false;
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

  private static char lastNonWhitespace(StringBuilder out) {
    for (int i = out.length() - 1; i >= 0; i--) {
      if (!Character.isWhitespace(out.charAt(i))) {
        return out.charAt(i);
      }
    }
    return 0;
  }

  private static boolean isIdentifierStart(char c) {
    return Character.isLetter(c) || c == '_';
  }

  private static boolean isIdentifierPart(char c) {
    return Character.isLetterOrDigit(c) || c == '_' || c == '$' || c == '#' || c == '@';
  }
}
