package datadog.trace.instrumentation.jdbc;

import datadog.trace.bootstrap.instrumentation.dbm.SQLCommenter;
import datadog.trace.bootstrap.instrumentation.jdbc.DBQueryInfo;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;

/**
 * Measures cached query-info lookup and SQL comment injection with and without a statement hash.
 * The 151-character query has two bind markers and no inline literals. {@link
 * #statementHashOnCacheMiss()} measures SQL scanning and hashing directly.
 *
 * <pre>{@code
 * ./gradlew :dd-java-agent:instrumentation:jdbc:jmh -Pjmh.includes=SQLCommenterStatementHashBenchmark -Pjmh.profilers=gc
 * }</pre>
 *
 * <p>Results (JDK 25, Linux aarch64, 16 cores, {@code @Fork(2)}, {@code -prof gc}):
 *
 * <pre>
 *   Benchmark                  ns/op          B/op
 *   withoutStatementHash        379.7 ± 2.7    784
 *   withStatementHash           437.4 ± 2.5    904
 *   statementHashOnCacheMiss   1657.9 ± 83.4   592
 * </pre>
 *
 * The cached-hash path adds about 60 ns and 120 B per prepare. Scanning and hashing this SQL costs
 * about 1660 ns and 592 B for the literal-free SQL, its UTF-8 bytes and the decimal string. That
 * result is reused for the first dialect while the query info remains cached; other dialects
 * recompute it on each prepare.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Fork(
    value = 2,
    jvmArgsAppend = {"-Ddd.service=orders", "-Ddd.env=prod", "-Ddd.version=1.2.3"})
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Threads(1)
@State(Scope.Thread)
public class SQLCommenterStatementHashBenchmark {

  static final String SQL =
      "SELECT o.id, o.status, o.total FROM orders o JOIN customers c ON c.id = o.customer_id"
          + " WHERE c.email = ? AND o.created_at > ? ORDER BY o.created_at DESC";

  @Benchmark
  public String withoutStatementHash() {
    DBQueryInfo.ofPreparedStatement(SQL);
    return SQLCommenter.inject(SQL, "orders-db", "postgresql", "db.internal", "shop", null, false);
  }

  @Benchmark
  public String withStatementHash() {
    final DBQueryInfo info = DBQueryInfo.ofPreparedStatementWithHash(SQL, "postgresql");
    return SQLCommenter.inject(
        SQL,
        "orders-db",
        "postgresql",
        "db.internal",
        "shop",
        null,
        info.getStatementHash(),
        false);
  }

  @Benchmark
  public String statementHashOnCacheMiss() {
    return DBQueryInfo.statementHash(SQL, "postgresql");
  }
}
