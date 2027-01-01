package datadog.trace.instrumentation.jdbc;

import static datadog.trace.agent.test.assertions.SpanMatcher.span;
import static datadog.trace.agent.test.assertions.TraceMatcher.trace;
import static datadog.trace.agent.test.utils.TraceUtils.runUnderTrace;
import static org.junit.jupiter.api.Assertions.assertThrows;

import datadog.trace.agent.test.AbstractInstrumentationTest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import org.junit.jupiter.api.Test;

/** Drivers reject null SQL, but the failed call must still be traced. */
class NullSqlStatementTest extends AbstractInstrumentationTest {

  @Test
  void tracesStatementWithNullSql() throws Exception {
    Class.forName("org.h2.Driver");
    try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:null_sql");
        Statement statement = connection.createStatement()) {
      // opening the connection can create traces of its own
      writer.start();
      runUnderTrace(
          "parent",
          () -> {
            assertThrows(Exception.class, () -> statement.execute(null));
            return null;
          });
    }

    assertTraces(
        trace(
            span().root().operationName("parent"),
            span().childOfPrevious().resourceName("DB Query"::contentEquals).type("sql").error()));
  }
}
