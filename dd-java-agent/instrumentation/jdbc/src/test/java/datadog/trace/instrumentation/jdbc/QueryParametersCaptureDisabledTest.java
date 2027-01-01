package datadog.trace.instrumentation.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import datadog.trace.bootstrap.instrumentation.jdbc.DBQueryInfo;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * The capture is off by default, and then not installed at all.
 */
class QueryParametersCaptureDisabledTest extends QueryParametersTestSupport {
  @Test
  void parametersAreNotCapturedByDefault() throws SQLException {
    try (PreparedStatement statement =
        h2.prepareStatement("SELECT * FROM orders WHERE id = ? AND status = ?")) {
      statement.setLong(1, 48213L);
      statement.setString(2, "SHIPPED");
      statement.executeQuery().close();
    }

    assertEquals(new TreeMap<>(), parameterTags(preparedStatementSpans(1).get(0)));
  }

  /**
   * The field is added by any installed module declaring the store, so none is installed.
   */
  @Test
  void statementsGetNoQueryParametersField() throws SQLException {
    try (PreparedStatement statement = h2.prepareStatement("SELECT * FROM orders WHERE id = ?")) {
      statement.setLong(1, 48213L);
      statement.executeQuery().close();
      // the store of the prepared statement spans shows that the agent added fields to the class
      assertTrue(hasContextField(statement.getClass(), "java.sql.Statement", DBQueryInfo.class));
      assertFalse(
          hasContextField(statement.getClass(), "java.sql.PreparedStatement", QueryParameters.class)
      );
    }
  }
}
