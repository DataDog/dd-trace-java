package datadog.trace.api;

import static datadog.trace.api.config.GeneralConfig.TRACE_OTEL_SEMANTICS_ENABLED;
import static datadog.trace.api.config.TracerConfig.TRACE_PEER_HOSTNAME_ENABLED;
import static datadog.trace.api.config.TracerConfig.TRACE_PEER_SERVICE_COMPONENT_OVERRIDES;
import static datadog.trace.api.config.TracerConfig.TRACE_PEER_SERVICE_DEFAULTS_ENABLED;
import static datadog.trace.api.config.TracerConfig.TRACE_PEER_SERVICE_MAPPING;
import static datadog.trace.api.config.TracerConfig.TRACE_REMOVE_INTEGRATION_SERVICE_NAMES_ENABLED;
import static datadog.trace.api.config.TracerConfig.TRACE_SPAN_ATTRIBUTE_SCHEMA;
import static java.util.Collections.emptyMap;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** Tests that {@link Config} delegates to the span naming config group. */
@ExtendWith(WithConfigExtension.class)
class ConfigNamingTest {
  @Test
  @SuppressWarnings("deprecation")
  @WithConfig(key = TRACE_SPAN_ATTRIBUTE_SCHEMA, value = "v1")
  @WithConfig(key = TRACE_PEER_SERVICE_DEFAULTS_ENABLED, value = "true")
  @WithConfig(key = TRACE_PEER_SERVICE_COMPONENT_OVERRIDES, value = "java-couchbase:couchbase")
  @WithConfig(key = TRACE_PEER_SERVICE_MAPPING, value = "service1:best_service")
  @WithConfig(key = TRACE_REMOVE_INTEGRATION_SERVICE_NAMES_ENABLED, value = "true")
  @WithConfig(key = TRACE_PEER_HOSTNAME_ENABLED, value = "false")
  void readsSettingsFromTheGroup() {
    Config config = Config.get();

    assertEquals(1, config.getSpanAttributeSchemaVersion());
    assertTrue(config.isPeerServiceDefaultsEnabled());
    assertEquals(
        singletonMap("java-couchbase", "couchbase"), config.getPeerServiceComponentOverrides());
    assertEquals(singletonMap("service1", "best_service"), config.getPeerServiceMapping());
    assertTrue(config.isRemoveIntegrationServiceNamesEnabled());
    assertFalse(config.isPeerHostNameEnabled());
  }

  @Test
  @SuppressWarnings("deprecation")
  void readsTheDefaults() {
    Config config = Config.get();

    assertEquals(0, config.getSpanAttributeSchemaVersion());
    assertFalse(config.isPeerServiceDefaultsEnabled());
    assertEquals(emptyMap(), config.getPeerServiceComponentOverrides());
    assertEquals(emptyMap(), config.getPeerServiceMapping());
    assertFalse(config.isRemoveIntegrationServiceNamesEnabled());
    assertTrue(config.isPeerHostNameEnabled());
  }

  @Test
  @WithConfig(key = TRACE_SPAN_ATTRIBUTE_SCHEMA, value = "v7")
  void fallsBackToTheFirstSchemaVersionWhenOutOfRange() {
    assertEquals(0, Config.get().getSpanAttributeSchemaVersion());
  }

  @Test
  @WithConfig(key = TRACE_OTEL_SEMANTICS_ENABLED, value = "true")
  @WithConfig(key = TRACE_SPAN_ATTRIBUTE_SCHEMA, value = "v1")
  @WithConfig(key = TRACE_PEER_SERVICE_DEFAULTS_ENABLED, value = "true")
  void forcesTheDatadogNamingOffWithTheOtelSemantics() {
    Config config = Config.get();

    assertEquals(1, config.getNamingConfig().schemaVersion());
    assertTrue(config.getNamingConfig().peerServiceDefaultsEnabled());
    assertEquals(0, config.getSpanAttributeSchemaVersion());
    assertFalse(config.isPeerServiceDefaultsEnabled());
  }

  @Test
  void exposesTheSettingsWithPropertyOverrides() {
    Properties properties = new Properties();
    properties.setProperty(TRACE_PEER_SERVICE_MAPPING, "a:b");

    Config config = Config.get(properties);

    assertEquals(singletonMap("a", "b"), config.getNamingConfig().peerServiceMapping());
    assertEquals(emptyMap(), Config.get().getNamingConfig().peerServiceMapping());
  }
}
