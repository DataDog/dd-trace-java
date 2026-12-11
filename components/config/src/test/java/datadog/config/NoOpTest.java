package datadog.config;

import static datadog.config.ConfigOrigin.ENV;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

import org.junit.jupiter.api.Test;

class NoOpTest {
  @Test
  void reporterIgnoresReports() {
    assertDoesNotThrow(
        () -> ConfigReporter.NO_OP.report("DD_SERVICE", "my-service", ENV, 2, null, false));
  }

  @Test
  void diagnosticsIgnoreEvents() {
    assertDoesNotThrow(() -> {
      ConfigDiagnostics.NO_OP.invalidValue(
          "DD_TRACE_ENABLED", "yes", ENV, new IllegalArgumentException(), false);
      ConfigDiagnostics.NO_OP.ambiguousSpelling("DD_APP_KEY", ENV, "dd.app-key", "dd.app.key");
      ConfigDiagnostics.NO_OP.undeclaredFamilyMember(
          "DD_TRACE_{name}_ENABLED", "DD_TRACE_UNKNOWN_ENABLED");
      ConfigDiagnostics.NO_OP.ignoredBuildTimeOverride(
          "DD_TRACE_KAFKA_ENABLED", true, false, false);
    });
  }
}
