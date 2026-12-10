package datadog.trace.bootstrap.instrumentation.jdbc;

import datadog.trace.api.cache.DDCache;
import datadog.trace.api.cache.DDCaches;
import datadog.trace.api.normalize.SQLNormalizer;
import datadog.trace.bootstrap.instrumentation.api.UTF8BytesString;
import datadog.trace.util.FNV64Hash;
import java.util.function.Function;
import java.util.function.ToIntFunction;

public class DBQueryInfo {

  private static final int COMBINED_SQL_LIMIT = 2 * 1024 * 1024; // characters

  private static final ToIntFunction<DBQueryInfo> SQL_WEIGHER = DBQueryInfo::weight;
  private static final DDCache<String, DBQueryInfo> CACHED_PREPARED_STATEMENTS =
      DDCaches.newFixedSizeWeightedCache(512, SQL_WEIGHER, COMBINED_SQL_LIMIT);
  private static final Function<String, DBQueryInfo> NORMALIZE = DBQueryInfo::new;

  public static DBQueryInfo ofStatement(String sql) {
    return NORMALIZE.apply(sql);
  }

  public static DBQueryInfo ofPreparedStatement(String sql) {
    return CACHED_PREPARED_STATEMENTS.computeIfAbsent(sql, NORMALIZE);
  }

  /**
   * Returns the info of {@link #ofPreparedStatement} with the {@link #getStatementHash() statement
   * hash} of {@code sql}, for statements whose comment carries the hash. It is a separate instance,
   * created and hashed once while the info stays cached, so that statements whose comment doesn't
   * carry the hash keep the cached info, without one.
   */
  public static DBQueryInfo ofPreparedStatementWithHash(String sql) {
    final DBQueryInfo info = ofPreparedStatement(sql);
    return null == info ? null : info.withStatementHash(sql);
  }

  private DBQueryInfo withStatementHash(String rawSql) {
    // no volatile: Hashed only has final fields, so any thread that reads it sees it fully built
    Hashed hashed = this.hashed;
    if (null == hashed) {
      synchronized (this) {
        hashed = this.hashed;
        if (null == hashed) {
          hashed = new Hashed(this, statementHash(rawSql));
          this.hashed = hashed;
        }
      }
    }
    return hashed;
  }

  /**
   * The statement hash links a prepared statement span to the SQL text the database receives. It is
   * the 64-bit FNV-1a hash (offset basis {@code 0xcbf29ce484222325}, prime {@code 0x100000001b3})
   * of the UTF-8 bytes of the SQL text passed to {@code Connection.prepareStatement} or {@code
   * prepareCall}, before any comment is injected, written as the decimal string of the hash read as
   * a signed 64-bit integer, like {@link Long#toString(long)}. Unpaired surrogates are encoded as
   * {@code '?'}, as {@link String#getBytes} does.
   *
   * <p>For example, {@code SELECT 1} hashes to {@code 1846049006458406130}.
   */
  public static String statementHash(String sql) {
    return Long.toString(FNV64Hash.generateHash(sql, FNV64Hash.Version.v1A));
  }

  private final UTF8BytesString operation;
  private final UTF8BytesString sql;

  /**
   * The same info with the statement hash, created on first use. A subclass, so that the instances
   * without a hash, created for every plain statement execution, don't hold a hash field.
   */
  private Hashed hashed;

  public DBQueryInfo(String sql) {
    this.sql = SQLNormalizer.normalize(sql);
    this.operation = UTF8BytesString.create(extractOperation(this.sql));
  }

  DBQueryInfo(DBQueryInfo info) {
    this.sql = info.sql;
    this.operation = info.operation;
  }

  public UTF8BytesString getOperation() {
    return operation;
  }

  public UTF8BytesString getSql() {
    return sql;
  }

  /**
   * @return the {@link #statementHash(String) statement hash} of an info returned by {@link
   *     #ofPreparedStatementWithHash}, {@code null} for the others
   */
  public String getStatementHash() {
    return null;
  }

  int weight() {
    return sql.length();
  }

  public static CharSequence extractOperation(CharSequence sql) {
    if (null == sql) {
      return null;
    }
    int start = 0;
    boolean insideComment = false;
    for (int i = 0; i < sql.length(); ++i) {
      char c = sql.charAt(i);
      if (c == '/' && i + 1 < sql.length() && sql.charAt(i + 1) == '*') {
        insideComment = true;
        i++;
        continue;
      }
      if (c == '*' && i + 1 < sql.length() && sql.charAt(i + 1) == '/') {
        insideComment = false;
        i++;
        continue;
      }
      if (!insideComment && Character.isAlphabetic(c)) {
        start = i;
        break;
      }
    }

    int firstWhitespace = -1;
    for (int i = start; i < sql.length(); ++i) {
      char c = sql.charAt(i);
      if (c == '/' && i + 1 < sql.length() && sql.charAt(i + 1) == '*') {
        insideComment = true;
        i++;
        continue;
      }
      if (c == '*' && i + 1 < sql.length() && sql.charAt(i + 1) == '/') {
        insideComment = false;
        i++;
        continue;
      }
      if (!insideComment && Character.isWhitespace(c)) {
        firstWhitespace = i;
        break;
      }
    }
    if (firstWhitespace > -1) {
      return sql.subSequence(start, firstWhitespace);
    }
    return null;
  }

  /** An info returned by {@link #ofPreparedStatementWithHash}. */
  private static final class Hashed extends DBQueryInfo {
    private final String statementHash;

    Hashed(DBQueryInfo info, String statementHash) {
      super(info);
      this.statementHash = statementHash;
    }

    @Override
    public String getStatementHash() {
      return statementHash;
    }
  }
}
