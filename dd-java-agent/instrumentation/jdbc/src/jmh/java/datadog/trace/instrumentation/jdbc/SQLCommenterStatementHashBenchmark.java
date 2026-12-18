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
 * The cost of the statement hash when a statement is prepared. Both prepares look up the cached
 * query info and inject the comment, as the prepare advice does; {@link #withStatementHash} also
 * adds {@code ddsth} from the cached hash. {@link #statementHashOnCacheMiss} is the hashing done
 * once per distinct SQL text.
 *
 * <pre>
 *   ./gradlew :dd-java-agent:instrumentation:jdbc:jmh -Pjmh.includes=SQLCommenterStatementHashBenchmark -Pjmh.profilers=gc
 * </pre>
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
 * The longer comment costs about 60 ns and 120 B per prepare. Removing the values from the 151
 * characters of SQL and hashing the result costs about 1660 ns and 592 B (the SQL without its
 * values, its UTF-8 bytes and the decimal string), once per cached SQL text.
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
