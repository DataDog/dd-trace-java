package datadog.trace.instrumentation.jdbc;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * An H2 function running a prepared statement while the statement calling it runs.
 */
public final class NestedQueryFunction {
  private NestedQueryFunction() {
  }

  public static long run(Connection connection) throws SQLException {
    try (PreparedStatement nested = connection.prepareStatement("SELECT ?")) {
      nested.setLong(1, 2L);
      try (ResultSet resultSet = nested.executeQuery()) {
        resultSet.next();
        return resultSet.getLong(1);
      }
    }
  }
}
