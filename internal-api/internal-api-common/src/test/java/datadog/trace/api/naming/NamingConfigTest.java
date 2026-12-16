package datadog.trace.api.naming;

import static datadog.config.ConfigOrigin.ENV;
import static datadog.config.ConfigOrigin.JVM_PROP;
import static datadog.config.test.ConfigAssertions.assertRuntimeKeyAtBuildTime;
import static datadog.trace.api.naming.NamingConfig.NAMING_CONFIG_DESC;
import static java.util.Collections.emptyMap;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.Config;
import datadog.config.source.MapConfigSource;
import datadog.config.test.TestConfigs;
import java.util.HashMap;
import java.util.Map;
import javax.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class NamingConfigTest {
  @Test
  void readsDeclaredDefaults() {
    NamingConfig config = TestConfigs.create(NAMING_CONFIG_DESC);

    assertEquals(0, config.schemaVersion());
    assertFalse(config.peerServiceDefaultsEnabled());
    assertEquals(emptyMap(), config.peerServiceComponentOverrides());
    assertEquals(emptyMap(), config.peerServiceMapping());
    assertFalse(config.removeIntegrationServiceNamesEnabled());
    assertTrue(config.peerHostNameEnabled());
  }

  @Test
  void defaultsToTheFirstSchemaVersionOutsideAzureFunctions() {
    assertEquals("v0", NamingConfig.defaultSchemaVersion());
  }

  @Test
  void readsConfiguredValues() {
    NamingConfig config =
        TestConfigs.builder()
            .set("DD_TRACE_SPAN_ATTRIBUTE_SCHEMA", "v1")
            .set("DD_TRACE_PEER_SERVICE_DEFAULTS_ENABLED", "true")
            .set("DD_TRACE_PEER_SERVICE_COMPONENT_OVERRIDES", "java-couchbase:couchbase")
            .set("DD_TRACE_PEER_SERVICE_MAPPING", "service1:best_service,userService:my_service")
            .set("DD_TRACE_REMOVE_INTEGRATION_SERVICE_NAMES_ENABLED", "true")
            .set("DD_TRACE_PEER_HOSTNAME_ENABLED", "false")
            .build()
            .load(NAMING_CONFIG_DESC);

    Map<String, String> mapping = new HashMap<>();
    mapping.put("service1", "best_service");
    mapping.put("userService", "my_service");
    assertEquals(1, config.schemaVersion());
    assertTrue(config.peerServiceDefaultsEnabled());
    assertEquals(
        singletonMap("java-couchbase", "couchbase"), config.peerServiceComponentOverrides());
    assertEquals(mapping, config.peerServiceMapping());
    assertTrue(config.removeIntegrationServiceNamesEnabled());
    assertFalse(config.peerHostNameEnabled());
  }

  @TableTest({
    "scenario      | value | expected",
    "unset         |       | 0       ",
    "v0            | v0    | 0       ",
    "v1            | v1    | 1       ",
    "bare number   | 1     | 1       ",
    "out of range  | v2    | 0       ",
    "leading zero  | v01   | 0       ",
    "negative      | v-1   | 0       ",
    "upper case    | V1    | 0       ",
    "not a version | one   | 0       ",
    "blank         | ''    | 0       "
  })
  void parsesTheSchemaVersion(@Nullable String value, int expected) {
    NamingConfig config =
        TestConfigs.create(NAMING_CONFIG_DESC, "DD_TRACE_SPAN_ATTRIBUTE_SCHEMA", value);

    assertEquals(expected, config.schemaVersion());
  }

  @TableTest({
    "scenario  | value | expected",
    "unset     |       | true    ",
    "false     | false | false   ",
    "numeric   | 0     | false   ",
    "uppercase | TRUE  | true    ",
    "invalid   | maybe | true    "
  })
  void readsThePeerHostnameSwitch(@Nullable String value, boolean expected) {
    NamingConfig config =
        TestConfigs.create(NAMING_CONFIG_DESC, "DD_TRACE_PEER_HOSTNAME_ENABLED", value);

    assertEquals(expected, config.peerHostNameEnabled());
  }

  @Test
  void mergesThePeerServiceMapsOfEverySource() {
    Map<String, String> properties = new HashMap<>();
    properties.put("DD_TRACE_PEER_SERVICE_MAPPING", "a:high");
    properties.put("DD_TRACE_PEER_SERVICE_COMPONENT_OVERRIDES", "c1:high");
    Map<String, String> environment = new HashMap<>();
    environment.put("DD_TRACE_PEER_SERVICE_MAPPING", "a:low,b:low");
    environment.put("DD_TRACE_PEER_SERVICE_COMPONENT_OVERRIDES", "c2:low");
    NamingConfig config =
        Config.builder()
            .sources(
                new MapConfigSource(properties, JVM_PROP), new MapConfigSource(environment, ENV))
            .build()
            .load(NAMING_CONFIG_DESC);

    Map<String, String> mapping = new HashMap<>();
    mapping.put("a", "high");
    mapping.put("b", "low");
    Map<String, String> overrides = new HashMap<>();
    overrides.put("c1", "high");
    overrides.put("c2", "low");
    assertEquals(mapping, config.peerServiceMapping());
    assertEquals(overrides, config.peerServiceComponentOverrides());
  }

  @Test
  void exposesUnmodifiableMaps() {
    NamingConfig config =
        TestConfigs.create(NAMING_CONFIG_DESC, "DD_TRACE_PEER_SERVICE_MAPPING", "a:b");

    assertThrows(
        UnsupportedOperationException.class, () -> config.peerServiceMapping().put("c", "d"));
  }

  @Test
  void readsTheNamingSchemaSettingsFromABuildTimeConfig() {
    NamingConfig config =
        TestConfigs.builder()
            .set("DD_TRACE_SPAN_ATTRIBUTE_SCHEMA", "v1")
            .set("DD_TRACE_PEER_SERVICE_DEFAULTS_ENABLED", "true")
            .set("DD_TRACE_PEER_SERVICE_COMPONENT_OVERRIDES", "a:b")
            .set("DD_TRACE_REMOVE_INTEGRATION_SERVICE_NAMES_ENABLED", "true")
            .buildTime()
            .build()
            .load(NAMING_CONFIG_DESC);

    assertEquals(1, config.schemaVersion());
    assertTrue(config.peerServiceDefaultsEnabled());
    assertEquals(singletonMap("a", "b"), config.peerServiceComponentOverrides());
    assertTrue(config.removeIntegrationServiceNamesEnabled());
    assertRuntimeKeyAtBuildTime(
        "NamingConfig.peerHostNameEnabled()",
        "DD_TRACE_PEER_HOSTNAME_ENABLED",
        config::peerHostNameEnabled);
    assertRuntimeKeyAtBuildTime(
        "NamingConfig.configuredPeerServiceMapping()",
        "DD_TRACE_PEER_SERVICE_MAPPING",
        config::peerServiceMapping);
  }
}
