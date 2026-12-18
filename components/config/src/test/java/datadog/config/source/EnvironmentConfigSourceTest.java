package datadog.config.source;

import static datadog.config.ConfigOrigin.ENV;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import datadog.environment.EnvironmentVariables;
import datadog.environment.EnvironmentVariables.EnvironmentVariablesProvider;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class EnvironmentConfigSourceTest {
  private final Map<String, String> environment = new HashMap<>();
  private EnvironmentVariablesProvider originalProvider;

  @BeforeEach
  void replaceEnvironment() {
    this.originalProvider = EnvironmentVariables.provider;
    EnvironmentVariables.provider =
        new EnvironmentVariablesProvider() {
          @Override
          public String get(String name) {
            return EnvironmentConfigSourceTest.this.environment.get(name);
          }

          @Override
          public Map<String, String> getAll() {
            return EnvironmentConfigSourceTest.this.environment;
          }
        };
  }

  @AfterEach
  void restoreEnvironment() {
    EnvironmentVariables.provider = this.originalProvider;
  }

  @TableTest({
    "scenario         | variable          | name              | expected",
    "declaration name | DD_SERVICE        | DD_SERVICE        | value   ",
    "otel name        | OTEL_SERVICE_NAME | OTEL_SERVICE_NAME | value   ",
    "lower case       | dd_service        | DD_SERVICE        |         ",
    "property form    | DD_SERVICE        | dd.service        |         "
  })
  void readsVariablesByExactName(String variable, String name, String expected) {
    this.environment.put(variable, "value");

    EnvironmentConfigSource source = new EnvironmentConfigSource(this.environment, false);

    assertEquals(expected, source.get(name));
  }

  @Test
  void readsSnapshotTakenAtConstruction() {
    this.environment.put("DD_SERVICE", "before");

    EnvironmentConfigSource source = new EnvironmentConfigSource();
    this.environment.put("DD_SERVICE", "after");
    this.environment.put("DD_ENV", "later");

    assertEquals("before", source.get("DD_SERVICE"));
    assertNull(source.get("DD_ENV"));
  }

  @Test
  void ignoresCaseWhenCaseInsensitive() {
    this.environment.put("Dd_Service", "value");

    EnvironmentConfigSource source = new EnvironmentConfigSource(this.environment, true);

    assertEquals("value", source.get("DD_SERVICE"));
  }

  @Test
  void hasEnvironmentOriginAndNoConfigId() {
    EnvironmentConfigSource source = new EnvironmentConfigSource();

    assertEquals(ENV, source.origin());
    assertNull(source.configId());
  }
}
