package datadog.trace.instrumentation.jdbc;

import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.agent.tooling.InstrumenterModule;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Helpers are inferred at build time from the advice the module installs, with the build's
 * configuration, where the capture is off. The capture classes must still be injected, or every
 * prepared statement loses its span when the capture is on in an application class loader.
 */
class QueryParametersHelpersTest {

  static Stream<InstrumenterModule> captureInstrumentations() {
    return Stream.of(
        new PreparedStatementInstrumentation(),
        new DB2PreparedStatementInstrumentation(),
        new StatementInstrumentation());
  }

  @ParameterizedTest
  @MethodSource("captureInstrumentations")
  void captureClassesAreInjected(InstrumenterModule module) {
    List<String> helpers = asList(module.helperClassNames());
    assertTrue(helpers.contains(QueryParameters.class.getName()), () -> "helpers: " + helpers);
    assertTrue(
        helpers.contains(QueryParameters.class.getName() + "$NamedParameter"),
        () -> "helpers: " + helpers);
  }
}
