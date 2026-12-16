package datadog.trace.api.debugger;

import static datadog.config.test.ConfigAssertions.assertRuntimeKeyAtBuildTime;
import static datadog.trace.api.debugger.SymbolDatabaseConfig.SYMBOL_DATABASE_CONFIG_DESC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.test.TestConfigs;
import org.junit.jupiter.api.Test;

class SymbolDatabaseConfigTest {
  @Test
  void readsTheDeclaredDefaults() {
    SymbolDatabaseConfig config = TestConfigs.create(SYMBOL_DATABASE_CONFIG_DESC);

    assertTrue(config.enabled());
    assertFalse(config.forceUpload());
    assertEquals(100, config.flushThreshold());
    assertTrue(config.compressed());
  }

  @Test
  void readsConfiguredValues() {
    SymbolDatabaseConfig config =
        TestConfigs.create(
            SYMBOL_DATABASE_CONFIG_DESC,
            "DD_SYMBOL_DATABASE_UPLOAD_ENABLED",
            "false",
            "DD_INTERNAL_FORCE_SYMBOL_DATABASE_UPLOAD",
            "true",
            "DD_SYMBOL_DATABASE_FLUSH_THRESHOLD",
            "10",
            "DD_SYMBOL_DATABASE_COMPRESSED",
            "false");

    assertFalse(config.enabled());
    assertTrue(config.forceUpload());
    assertEquals(10, config.flushThreshold());
    assertFalse(config.compressed());
  }

  @Test
  void holdsOnlyRuntimeSettings() {
    SymbolDatabaseConfig config =
        TestConfigs.builder().buildTime().build().load(SYMBOL_DATABASE_CONFIG_DESC);

    assertRuntimeKeyAtBuildTime(
        "SymbolDatabaseConfig.enabled()", "DD_SYMBOL_DATABASE_UPLOAD_ENABLED", config::enabled);
  }
}
