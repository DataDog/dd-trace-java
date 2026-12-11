package datadog.crashtracking;

import static datadog.trace.api.crashtracking.CrashTrackingConfig.CRASH_TRACKING_CONFIG_DESC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import datadog.config.test.TestConfigs;
import datadog.trace.api.Config;
import datadog.trace.api.ProcessTags;
import datadog.trace.api.WellKnownTags;
import datadog.trace.api.crashtracking.CrashTrackingConfig;
import java.io.File;
import java.io.IOException;
import java.util.Collections;
import java.util.Objects;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

public class ConfigManagerTest {
  @Test
  public void testConfigWriteAndRead() throws IOException {
    Config config = mock(Config.class);
    when(config.getWellKnownTags())
        .thenReturn(new WellKnownTags("1234", "", "env", "service", "version", ""));
    when(config.getMergedCrashTrackingTags()).thenReturn(Collections.singletonMap("key", "value"));
    File tmpFile = File.createTempFile("ConfigManagerTest", null);
    tmpFile.deleteOnExit();
    CrashTrackingConfig crashTracking =
        TestConfigs.create(
            CRASH_TRACKING_CONFIG_DESC,
            "DD_CRASHTRACKING_ERRORS_INTAKE_ENABLED",
            "true",
            "DD_CRASHTRACKING_EXTENDED_INFO_ENABLED",
            "true");
    ConfigManager.writeConfigToFile(config, crashTracking, tmpFile);
    ConfigManager.StoredConfig deserialized =
        ConfigManager.readConfig(
            Config.get(),
            TestConfigs.create(
                CRASH_TRACKING_CONFIG_DESC, "DD_CRASHTRACKING_ERRORS_INTAKE_ENABLED", "false"),
            tmpFile);
    Assertions.assertNotNull(deserialized);
    assertEquals("service", deserialized.service);
    assertEquals("version", deserialized.version);
    assertEquals("env", deserialized.env);
    assertEquals("key:value", deserialized.tags);
    assertEquals("1234", deserialized.runtimeId);
    assertEquals(
        Objects.requireNonNull(ProcessTags.getTagsForSerialization()).toString(),
        deserialized.processTags);
    assertFalse(deserialized.agentless);
    assertTrue(deserialized.sendToErrorTracking);
    assertTrue(deserialized.extendedInfoEnabled);
  }

  @Test
  public void testStoredConfigDefaults() {
    Config config = mock(Config.class);
    when(config.getServiceName()).thenReturn("service");
    when(config.getVersion()).thenReturn("version");
    when(config.getEnv()).thenReturn("env");
    CrashTrackingConfig crashTracking =
        TestConfigs.create(
            CRASH_TRACKING_CONFIG_DESC, "DD_CRASHTRACKING_ERRORS_INTAKE_ENABLED", "false");
    ConfigManager.StoredConfig storedConfig =
        new ConfigManager.StoredConfig.Builder(config, crashTracking).build();
    assertEquals("service", storedConfig.service);
    assertEquals("version", storedConfig.version);
    assertEquals("env", storedConfig.env);
    assertFalse(storedConfig.agentless);
    assertFalse(storedConfig.sendToErrorTracking);
    assertFalse(storedConfig.extendedInfoEnabled);
  }
}
