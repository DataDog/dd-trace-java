package datadog.config.source;

import static datadog.config.ConfigOrigin.JVM_PROP;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import datadog.config.RecordingDiagnostics;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class PropertiesConfigSourceTest {
  @TableTest({
    "scenario         | propertyName      | name              | expected",
    "dotted           | dd.app.key        | DD_APP_KEY        | value   ",
    "dashed           | dd.app-key        | DD_APP_KEY        | value   ",
    "underscored      | dd.app_key        | DD_APP_KEY        | value   ",
    "otel             | otel.service.name | OTEL_SERVICE_NAME | value   ",
    "unprefixed       | service.name      | DD_SERVICE_NAME   |         ",
    "unprefixed as is | service.name      | service.name      |         "
  })
  void readsPropertiesByDeclarationName(String propertyName, String name, String expected) {
    Properties properties = new Properties();
    properties.setProperty(propertyName, "value");

    PropertiesConfigSource source = new PropertiesConfigSource(properties);

    assertEquals(expected, source.get(name));
  }

  @Test
  void readsDefaultsAndIgnoresLaterChanges() {
    Properties defaults = new Properties();
    defaults.setProperty("dd.env", "staging");
    Properties properties = new Properties(defaults);
    properties.setProperty("dd.service", "my-service");

    PropertiesConfigSource source = new PropertiesConfigSource(properties);
    properties.setProperty("dd.service", "changed");
    properties.setProperty("dd.version", "1.0");

    assertEquals("my-service", source.get("DD_SERVICE"));
    assertEquals("staging", source.get("DD_ENV"));
    assertNull(source.get("DD_VERSION"));
  }

  @Test
  void reportsAmbiguousSpellings() {
    Properties properties = new Properties();
    properties.setProperty("dd.service.name", "dotted");
    properties.setProperty("dd.service-name", "dashed");
    RecordingDiagnostics diagnostics = new RecordingDiagnostics();

    PropertiesConfigSource source = new PropertiesConfigSource(properties, diagnostics);

    assertEquals("dashed", source.get("DD_SERVICE_NAME"));
    assertEquals(
        singletonList("DD_SERVICE_NAME JVM_PROP dd.service-name dd.service.name"),
        diagnostics.events);
  }

  @Test
  void hasJvmPropertiesOriginAndNoConfigId() {
    PropertiesConfigSource source = new PropertiesConfigSource(new Properties());

    assertEquals(JVM_PROP, source.origin());
    assertNull(source.configId());
    assertNull(source.get("DD_SERVICE"));
  }
}
