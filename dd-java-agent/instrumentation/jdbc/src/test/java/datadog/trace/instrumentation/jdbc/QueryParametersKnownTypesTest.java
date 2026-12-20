package datadog.trace.instrumentation.jdbc;

import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * MariaDB Connector/J declares its setters, {@code clearParameters}, {@code registerOutParameter}
 * and batches on base classes. The capture needs them as known types, but the span module must not
 * match them: it would also start spans for the batch methods they declare, with the default
 * config, where the capture is off.
 */
class QueryParametersKnownTypesTest {

  @ParameterizedTest
  @ValueSource(
      strings = {
        "org.mariadb.jdbc.BasePrepareStatement",
        "org.mariadb.jdbc.CallableProcedureStatement",
        "org.mariadb.jdbc.CallableFunctionStatement",
        "org.mariadb.jdbc.BasePreparedStatement",
        "org.mariadb.jdbc.BaseCallableStatement",
        "org.mariadb.jdbc.FunctionStatement"
      })
  void mariaDbBaseClassesAreOnlyKnownToTheCapture(String type) {
    List<String> captureTypes =
        asList(new PreparedStatementQueryParametersInstrumentation().knownMatchingTypes());
    List<String> spanTypes = asList(new PreparedStatementInstrumentation().knownMatchingTypes());

    assertTrue(captureTypes.contains(type), () -> "capture types: " + captureTypes);
    assertFalse(spanTypes.contains(type), () -> "span types: " + spanTypes);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"org.mariadb.jdbc.ServerPreparedStatement", "org.h2.jdbc.JdbcPreparedStatement"})
  void theCaptureKnowsEveryTypeOfTheSpanModule(String type) {
    assertTrue(
        asList(new PreparedStatementQueryParametersInstrumentation().knownMatchingTypes())
            .contains(type));
  }
}
