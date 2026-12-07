package datadog.trace.instrumentation.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.lang.reflect.Field;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/** The capture is off by default. */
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

  @Test
  void statementsGetNoCaptureState() throws Exception {
    try (PreparedStatement statement = h2.prepareStatement("SELECT * FROM orders WHERE id = ?")) {
      statement.setLong(1, 48213L);
      statement.executeQuery().close();

      // the advice is always installed, but records nothing while the capture is off
      List<String> fields = injectedContextFields(statement.getClass());
      assertFalse(fields.isEmpty());
      for (String name : fields) {
        Field field = statement.getClass().getDeclaredField(name);
        field.setAccessible(true);
        assertNull(field.get(statement), name);
      }
    }
  }
}
