package datadog.trace.instrumentation.jdbc;

import static datadog.trace.agent.test.utils.TraceUtils.runUnderTrace;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mchange.v2.c3p0.ComboPooledDataSource;
import com.mchange.v2.c3p0.ConnectionTester;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.core.DDSpan;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * c3p0 0.10+ sets no connection tester by default and runs its own built-in check, a {@code
 * preferredTestQuery} here; that check is muted like the older testers, while an
 * application-supplied tester stays traced. Public so H2 can call {@link #ping()}.
 */
public class C3p0LatestPoolValidationTest extends AbstractInstrumentationTest {
  private static final String URL = "jdbc:h2:mem:c3p0_latest_validation;DB_CLOSE_DELAY=-1";

  private static final AtomicInteger PINGS = new AtomicInteger();

  /** Called by H2 for {@code PING()}, so a test can't pass without validating. */
  public static int ping() {
    PINGS.incrementAndGet();
    return 1;
  }

  @BeforeAll
  static void setUpDatabase() throws Exception {
    Class.forName("org.h2.Driver");
    try (Connection connection = DriverManager.getConnection(URL);
        Statement statement = connection.createStatement()) {
      statement.execute(
          "CREATE ALIAS IF NOT EXISTS PING FOR \""
              + C3p0LatestPoolValidationTest.class.getName()
              + ".ping\"");
    }
  }

  @Test
  void theBuiltInCheckCreatesNoSpans() throws Exception {
    ComboPooledDataSource c3p0 = pool();
    c3p0.setPreferredTestQuery("SELECT PING()");
    try {
      c3p0.getConnection().close();
      int pingsBefore = PINGS.get();
      runUnderTrace(
          "parent",
          () -> {
            try (Connection connection = c3p0.getConnection();
                Statement statement = connection.createStatement()) {
              statement.execute("SELECT 2 AS app_query");
            }
            return null;
          });
      assertTrue(PINGS.get() > pingsBefore, "the pool didn't validate on checkout");
    } finally {
      c3p0.close();
    }

    blockUntilTracesMatch(traces -> find("SELECT ? AS app_query") != null);
    for (List<DDSpan> trace : writer) {
      for (DDSpan span : trace) {
        assertFalse(
            span.getResourceName().toString().contains("PING"),
            "built-in validation query traced: " + span);
      }
    }
  }

  @Test
  void anApplicationTesterStaysTraced() throws Exception {
    ComboPooledDataSource c3p0 = pool();
    c3p0.setConnectionTesterClassName(CustomTester.class.getName());
    try {
      c3p0.getConnection().close();
      runUnderTrace(
          "parent",
          () -> {
            c3p0.getConnection().close();
            return null;
          });
    } finally {
      c3p0.close();
    }

    // c3p0 may run the check on one of its helper threads, outside the parent
    blockUntilTracesMatch(traces -> find("SELECT ? AS custom_check") != null);
  }

  /** A c3p0 connection tester supplied by the application. */
  public static final class CustomTester implements ConnectionTester {
    @Override
    public int activeCheckConnection(Connection connection) {
      try (Statement statement = connection.createStatement()) {
        statement.execute("SELECT 4 AS custom_check");
        return CONNECTION_IS_OKAY;
      } catch (Exception e) {
        return CONNECTION_IS_INVALID;
      }
    }

    @Override
    public int statusOnException(Connection connection, Throwable throwable) {
      return CONNECTION_IS_INVALID;
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof CustomTester;
    }

    @Override
    public int hashCode() {
      return CustomTester.class.hashCode();
    }
  }

  private static ComboPooledDataSource pool() throws Exception {
    ComboPooledDataSource c3p0 = new ComboPooledDataSource();
    c3p0.setDriverClass("org.h2.Driver");
    c3p0.setJdbcUrl(URL);
    c3p0.setTestConnectionOnCheckout(true);
    c3p0.setMinPoolSize(1);
    c3p0.setInitialPoolSize(1);
    c3p0.setMaxPoolSize(1);
    return c3p0;
  }

  private DDSpan find(String resource) {
    for (List<DDSpan> trace : writer) {
      for (DDSpan span : trace) {
        if (resource.contentEquals(span.getResourceName())) {
          return span;
        }
      }
    }
    return null;
  }
}
