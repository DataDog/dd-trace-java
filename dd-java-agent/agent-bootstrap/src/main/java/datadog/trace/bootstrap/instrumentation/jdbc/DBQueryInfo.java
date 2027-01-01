package datadog.trace.bootstrap.instrumentation.jdbc;

import datadog.trace.api.cache.DDCache;
import datadog.trace.api.cache.DDCaches;
import datadog.trace.api.normalize.SQLNormalizer;
import datadog.trace.bootstrap.instrumentation.api.UTF8BytesString;
import datadog.trace.util.FNV64Hash;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.util.function.Function;
import java.util.function.ToIntFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class DBQueryInfo {

  private static final Logger log = LoggerFactory.getLogger(DBQueryInfo.class);

  private static final int COMBINED_SQL_LIMIT = 2 * 1024 * 1024; // characters

  /**
   * SQL longer than this has no statement hash, which bounds the scan and hash on the application
   * thread to about 0.5 ms and 100 KiB (about 15 ns and 3 B per character). They run again on each
   * prepare for SQL the cache doesn't keep, likelier for long SQL since the cache is weighed by
   * length, and for SQL prepared for a second type of database. Hand-written and ORM SQL is rarely
   * this long.
   */
  private static final int STATEMENT_HASH_SQL_LIMIT = 32 * 1024; // characters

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
   * Returns query info with a statement hash for the connection's SQL dialect.
   *
   * <p>SQL longer than {@code STATEMENT_HASH_SQL_LIMIT} (32 Ki) characters has no hash, and is
   * neither looked up in the cache nor scanned.
   *
   * <p>The hash result, including failure to produce a hash, is cached for the first dialect until
   * the prepared-statement cache entry is evicted. Hashes for other dialects are recomputed on each
   * call.
   *
   * <p>Hashed info is a separate instance so statements whose SQL comment has no hash can keep
   * using the shared info returned by {@link #ofPreparedStatement(String)}.
   *
   * @param sql the SQL passed to {@code prepareStatement} or {@code prepareCall}, before comment
   *     injection
   * @param dbType the connection's {@link LiteralFreeSQL#dbType(DBInfo) database type}
   * @return query info with a hash, or {@code null} when a hash cannot be computed
   */
  public static DBQueryInfo ofPreparedStatementWithHash(String sql, String dbType) {
    if (null == sql || sql.length() > STATEMENT_HASH_SQL_LIMIT) {
      return null;
    }
    final DBQueryInfo info = ofPreparedStatement(sql);
    return null == info ? null : info.withStatementHash(sql, LiteralFreeSQL.Dialect.of(dbType));
  }

  @SuppressFBWarnings(
      value = "DC_DOUBLECHECK",
      justification =
          "Hashed is assigned after construction; unlocked reads see its initialized final fields.")
  private DBQueryInfo withStatementHash(String rawSql, LiteralFreeSQL.Dialect dialect) {
    Hashed hashed = this.hashed;
    if (null == hashed) {
      synchronized (this) {
        hashed = this.hashed;
        if (null == hashed) {
          // also cached without a hash, so that the SQL isn't scanned again
          hashed = new Hashed(this, dialect, statementHash(rawSql, dialect));
          this.hashed = hashed;
        }
      }
    }
    if (hashed.dialect != dialect) {
      // the same SQL for another type of database, which can quote values differently: hashed
      // again, without caching, since that is rare
      hashed = new Hashed(this, dialect, statementHash(rawSql, dialect));
    }
    return null == hashed.statementHash ? null : hashed;
  }

  /**
   * Computes the statement hash used to match a prepared-statement span to its DBM SQL comment.
   *
   * <p>The hash is 64-bit FNV-1a over the UTF-8 bytes of the {@link LiteralFreeSQL literal-free
   * form} of the SQL passed to {@code prepareStatement} or {@code prepareCall}, before DBM comment
   * injection. The result is formatted as signed decimal with {@link Long#toString(long)}.
   *
   * <p>Inline values are removed using the database's quoting rules to preserve span-resource
   * obfuscation. Using the same value in the SQL comment and span lets DBM correlate them without
   * recomputing the hash from the database's SQL text.
   *
   * @param sql the SQL text before DBM comment injection
   * @param dbType the connection's {@link LiteralFreeSQL#dbType(DBInfo) database type}
   * @return the hash, or {@code null} if literal removal or hashing fails
   */
  public static String statementHash(String sql, String dbType) {
    return statementHash(sql, LiteralFreeSQL.Dialect.of(dbType));
  }

  private static String statementHash(String sql, LiteralFreeSQL.Dialect dialect) {
    try {
      final String literalFree = LiteralFreeSQL.of(sql, dialect);
      return null == literalFree
          ? null
          : Long.toString(FNV64Hash.generateHash(literalFree, FNV64Hash.Version.v1A));
    } catch (Throwable t) {
      // no hash rather than a failed prepare advice, which would leave the call depth set and turn
      // off comment injection on the thread; cached like any SQL without a hash, so logged once
      log.debug("Failed to compute the statement hash of a prepared statement", t);
      return null;
    }
  }

  private final UTF8BytesString operation;
  private final UTF8BytesString sql;

  /**
   * The same info with the statement hash, created on first use. A subclass, so that the instances
   * without a hash, created for every plain statement execution, don't hold a hash field.
   */
  @SuppressFBWarnings(
      value = "IS2_INCONSISTENT_SYNC",
      justification =
          "A null read is rechecked under the lock; non-null reads use Hashed's final fields.")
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
   * @return the {@link #statementHash(String, String) statement hash}, or {@code null} for query
   *     info created without a hash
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
    private final LiteralFreeSQL.Dialect dialect;
    private final String statementHash;

    Hashed(DBQueryInfo info, LiteralFreeSQL.Dialect dialect, String statementHash) {
      super(info);
      this.dialect = dialect;
      this.statementHash = statementHash;
    }

    @Override
    public String getStatementHash() {
      return statementHash;
    }
  }
}
