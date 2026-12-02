package datadog.config.internal;

import static datadog.config.ConfigOrigin.JVM_PROP;
import static java.util.Collections.emptySet;
import static java.util.Collections.singleton;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.RecordingDiagnostics;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class PropertyNamesTest {
  @TableTest({
    "scenario              | propertyName           | name             ",
    "dotted                | dd.app.key             | DD_APP_KEY       ",
    "dashed                | dd.app-key             | DD_APP_KEY       ",
    "underscored           | dd.app_key             | DD_APP_KEY       ",
    "environment form      | DD_APP_KEY             | DD_APP_KEY       ",
    "mixed case            | Dd.App-Key             | DD_APP_KEY       ",
    "otel                  | otel.service.name      | OTEL_SERVICE_NAME",
    "otel environment form | OTEL_SERVICE_NAME      | OTEL_SERVICE_NAME",
    "otel mixed spelling   | Otel.service_name      | OTEL_SERVICE_NAME",
    "unprefixed            | service.name           |                  ",
    "prefix without dot    | ddservice              |                  ",
    "other system property | java.home              |                  ",
    "underscore first      | _dd.config.file.status |                  "
  })
  void normalizesPropertyNames(String propertyName, String name) {
    assertEquals(name, PropertyNames.toDeclarationName(propertyName));
  }

  @TableTest({
    "scenario         | name          | normalized   ",
    "lower case       | kafka         | KAFKA        ",
    "dotted           | akka.http     | AKKA_HTTP    ",
    "dashed and mixed | Jakarta-RS    | JAKARTA_RS   ",
    "environment form | GOOGLE_PUBSUB | GOOGLE_PUBSUB"
  })
  void normalizesNames(String name, String normalized) {
    assertEquals(normalized, PropertyNames.normalize(name));
  }

  @Test
  void firstSpellingInLexicographicOrderWins() {
    Map<String, String> properties = new HashMap<>();
    properties.put("dd.app_key", "underscored");
    properties.put("dd.app.key", "dotted");
    properties.put("dd.app-key", "dashed");
    properties.put("dd.service", "service");
    RecordingDiagnostics diagnostics = new RecordingDiagnostics();

    Map<String, String> index = PropertyNames.index(properties, emptySet(), JVM_PROP, diagnostics);

    assertEquals("dashed", index.get("DD_APP_KEY"));
    assertEquals("service", index.get("DD_SERVICE"));
    assertEquals(2, index.size());
    assertEquals(2, diagnostics.events.size());
    assertEquals("DD_APP_KEY JVM_PROP dd.app-key dd.app.key", diagnostics.events.get(0));
    assertEquals("DD_APP_KEY JVM_PROP dd.app-key dd.app_key", diagnostics.events.get(1));
  }

  @Test
  void skipsRefusedNamesAndMissingValues() {
    Map<String, String> properties = new HashMap<>();
    properties.put("dd.api.key", "refused");
    properties.put("dd.api-key", "refused");
    properties.put("dd.env", null);
    properties.put("dd.service", "service");
    RecordingDiagnostics diagnostics = new RecordingDiagnostics();

    Map<String, String> index =
        PropertyNames.index(properties, singleton("DD_API_KEY"), JVM_PROP, diagnostics);

    assertEquals(1, index.size());
    assertEquals("service", index.get("DD_SERVICE"));
    assertTrue(diagnostics.events.isEmpty());
  }
}
