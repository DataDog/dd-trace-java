package datadog.config.source;

import static datadog.config.ConfigOrigin.JVM_PROP;
import static java.util.Arrays.asList;
import static java.util.Collections.emptySet;
import static java.util.Collections.singletonList;
import static java.util.stream.Collectors.toList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import datadog.config.RecordingDiagnostics;
import datadog.environment.SystemProperties;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class SystemPropertiesConfigSourceTest {
  private static final List<String> REFUSED_NAMES =
      asList("DD_API_KEY", "DD_APPLICATION_KEY", "DD_APP_KEY");

  private final List<String> setProperties = new ArrayList<>();

  @AfterEach
  void clearProperties() {
    for (String property : this.setProperties) {
      SystemProperties.clear(property);
    }
  }

  @TableTest({
    "scenario         | propertyName               | name                       | expected",
    "dotted           | dd.config.component.test   | DD_CONFIG_COMPONENT_TEST   | value   ",
    "dashed           | dd.config-component-test   | DD_CONFIG_COMPONENT_TEST   | value   ",
    "underscored      | dd.config_component_test   | DD_CONFIG_COMPONENT_TEST   | value   ",
    "environment form | DD_CONFIG_COMPONENT_TEST   | DD_CONFIG_COMPONENT_TEST   | value   ",
    "otel             | otel.config.component.test | OTEL_CONFIG_COMPONENT_TEST | value   ",
    "not prefixed     | config.component.test      | DD_CONFIG_COMPONENT_TEST   |         ",
    "exact name only  | dd.config.component.test   | dd.config.component.test   |         "
  })
  void readsPrefixedSystemPropertiesByDeclarationName(
      String propertyName, String name, String expected) {
    setProperty(propertyName, "value");

    SystemPropertiesConfigSource source = new SystemPropertiesConfigSource(emptySet());

    assertEquals(expected, source.get(name));
  }

  @TableTest({
    "scenario            | propertyName       | name              ",
    "api key dotted      | dd.api.key         | DD_API_KEY        ",
    "api key dashed      | dd.api-key         | DD_API_KEY        ",
    "api key underscored | dd.api_key         | DD_API_KEY        ",
    "api key env form    | DD_API_KEY         | DD_API_KEY        ",
    "api key mixed case  | Dd.Api-Key         | DD_API_KEY        ",
    "application key     | dd.application.key | DD_APPLICATION_KEY",
    "app key dashed      | dd.app-key         | DD_APP_KEY        ",
    "app key dotted      | dd.app.key         | DD_APP_KEY        "
  })
  void refusesNamesWhateverTheSpelling(String propertyName, String name) {
    setProperty(propertyName, "secret");
    setProperty("dd.config.component.test", "value");

    SystemPropertiesConfigSource source = new SystemPropertiesConfigSource(REFUSED_NAMES);

    assertNull(source.get(name));
    assertEquals("value", source.get("DD_CONFIG_COMPONENT_TEST"));
  }

  @Test
  void readsSnapshotTakenAtConstruction() {
    setProperty("dd.config.component.test", "before");

    SystemPropertiesConfigSource source = new SystemPropertiesConfigSource(emptySet());
    setProperty("dd.config.component.test", "after");
    setProperty("dd.config.component.later", "later");

    assertEquals("before", source.get("DD_CONFIG_COMPONENT_TEST"));
    assertNull(source.get("DD_CONFIG_COMPONENT_LATER"));
  }

  @Test
  void reportsAmbiguousSpellings() {
    setProperty("dd.config.component.test", "dotted");
    setProperty("dd.config-component-test", "dashed");
    RecordingDiagnostics diagnostics = new RecordingDiagnostics();

    SystemPropertiesConfigSource source = new SystemPropertiesConfigSource(emptySet(), diagnostics);

    assertEquals("dashed", source.get("DD_CONFIG_COMPONENT_TEST"));
    assertEquals(
        singletonList(
            "DD_CONFIG_COMPONENT_TEST JVM_PROP dd.config-component-test dd.config.component.test"),
        diagnostics.events.stream()
            .filter(event -> event.startsWith("DD_CONFIG_COMPONENT_TEST "))
            .collect(toList()));
  }

  @Test
  void hasJvmPropertiesOriginAndNoConfigId() {
    SystemPropertiesConfigSource source = new SystemPropertiesConfigSource(emptySet());

    assertEquals(JVM_PROP, source.origin());
    assertNull(source.configId());
  }

  private void setProperty(String name, String value) {
    SystemProperties.set(name, value);
    this.setProperties.add(name);
  }
}
