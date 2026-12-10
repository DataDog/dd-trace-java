package datadog.trace.api.debugger;

import static datadog.config.test.ConfigAssertions.assertRuntimeKeyAtBuildTime;
import static datadog.trace.api.debugger.DynamicInstrumentationConfig.DYNAMIC_INSTRUMENTATION_CONFIG_DESC;
import static java.util.Arrays.asList;
import static java.util.Collections.emptySet;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.test.TestConfigs;
import java.util.LinkedHashSet;
import java.util.List;
import javax.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class DynamicInstrumentationConfigTest {
  @Test
  void readsTheDeclaredDefaults() {
    DynamicInstrumentationConfig config = TestConfigs.create(DYNAMIC_INSTRUMENTATION_CONFIG_DESC);

    assertFalse(config.enabled());
    assertNull(config.snapshotUrl());
    assertNull(config.probeFile());
    assertEquals(30, config.uploadTimeout());
    assertEquals(0, config.uploadFlushInterval());
    assertEquals(100, config.uploadBatchSize());
    assertEquals(1024, config.maxPayloadSize());
    assertEquals(1024 * 1024L, config.maxPayloadSizeBytes());
    assertFalse(config.metricsEnabled());
    assertFalse(config.classFileDumpEnabled());
    assertEquals(1, config.pollInterval());
    assertEquals(3600, config.diagnosticsInterval());
    assertTrue(config.verifyByteCode());
    assertNull(config.instrumentTheWorld());
    assertNull(config.excludeFiles());
    assertNull(config.includeFiles());
    assertEquals("WALL-PAUSE-DETECTOR", config.timeoutCheckerMode());
    assertEquals(100, config.captureTimeout());
    assertEquals(50, config.evalTimeout());
    assertEquals("", config.redactedIdentifiers());
    assertEquals(emptySet(), config.redactionExcludedIdentifiers());
    assertEquals("", config.redactedTypes());
    assertEquals(1, config.localVarHoistingLevel());
    assertTrue(config.sourceFileTrackingEnabled());
    assertFalse(config.synchronousSourceFileTrackingEnabled());
  }

  @Test
  void readsConfiguredValues() {
    DynamicInstrumentationConfig config =
        TestConfigs.builder()
            .set("DD_DYNAMIC_INSTRUMENTATION_ENABLED", "true")
            .set("DD_DYNAMIC_INSTRUMENTATION_SNAPSHOT_URL", "http://localhost:8126/snapshots")
            .set("DD_DYNAMIC_INSTRUMENTATION_PROBE_FILE", "/tmp/probes.json")
            .set("DD_DYNAMIC_INSTRUMENTATION_UPLOAD_TIMEOUT", "10")
            .set("DD_DYNAMIC_INSTRUMENTATION_UPLOAD_FLUSH_INTERVAL", "234")
            .set("DD_DYNAMIC_INSTRUMENTATION_UPLOAD_BATCH_SIZE", "200")
            .set("DD_DYNAMIC_INSTRUMENTATION_MAX_PAYLOAD_SIZE", "2")
            .set("DD_DYNAMIC_INSTRUMENTATION_METRICS_ENABLED", "true")
            .set("DD_DYNAMIC_INSTRUMENTATION_CLASSFILE_DUMP_ENABLED", "true")
            .set("DD_DYNAMIC_INSTRUMENTATION_POLL_INTERVAL", "10")
            .set("DD_DYNAMIC_INSTRUMENTATION_DIAGNOSTICS_INTERVAL", "60")
            .set("DD_DYNAMIC_INSTRUMENTATION_VERIFY_BYTECODE", "false")
            .set("DD_DYNAMIC_INSTRUMENTATION_INSTRUMENT_THE_WORLD", "method")
            .set("DD_DYNAMIC_INSTRUMENTATION_EXCLUDE_FILES", "/tmp/exclude")
            .set("DD_DYNAMIC_INSTRUMENTATION_INCLUDE_FILES", "/tmp/include")
            .set("DD_INTERNAL_DYNAMIC_INSTRUMENTATION_TIMEOUT_CHECKER_MODE", "CPU")
            .set("DD_DYNAMIC_INSTRUMENTATION_CAPTURE_TIMEOUT_MS", "200")
            .set("DD_DYNAMIC_INSTRUMENTATION_EVALUATION_TIMEOUT_MS", "20")
            .set("DD_DYNAMIC_INSTRUMENTATION_REDACTED_IDENTIFIERS", "secret,token")
            .set("DD_DYNAMIC_INSTRUMENTATION_REDACTION_EXCLUDED_IDENTIFIERS", "password, auth")
            .set("DD_DYNAMIC_INSTRUMENTATION_REDACTED_TYPES", "com.example.*")
            .set("DD_DYNAMIC_INSTRUMENTATION_LOCALVAR_HOISTING_LEVEL", "0")
            .set("DD_DYNAMIC_INSTRUMENTATION_SOURCE_FILE_TRACKING_ENABLED", "false")
            .set(
                "DD_INTERNAL_DYNAMIC_INSTRUMENTATION_SYNCHRONOUS_SOURCE_FILE_TRACKING_ENABLED",
                "true")
            .build()
            .load(DYNAMIC_INSTRUMENTATION_CONFIG_DESC);

    assertTrue(config.enabled());
    assertEquals("http://localhost:8126/snapshots", config.snapshotUrl());
    assertEquals("/tmp/probes.json", config.probeFile());
    assertEquals(10, config.uploadTimeout());
    assertEquals(234, config.uploadFlushInterval());
    assertEquals(200, config.uploadBatchSize());
    assertEquals(2, config.maxPayloadSize());
    assertEquals(2048L, config.maxPayloadSizeBytes());
    assertTrue(config.metricsEnabled());
    assertTrue(config.classFileDumpEnabled());
    assertEquals(10, config.pollInterval());
    assertEquals(60, config.diagnosticsInterval());
    assertFalse(config.verifyByteCode());
    assertEquals("method", config.instrumentTheWorld());
    assertEquals("/tmp/exclude", config.excludeFiles());
    assertEquals("/tmp/include", config.includeFiles());
    assertEquals("CPU", config.timeoutCheckerMode());
    assertEquals(200, config.captureTimeout());
    assertEquals(20, config.evalTimeout());
    assertEquals("secret,token", config.redactedIdentifiers());
    assertEquals(
        new LinkedHashSet<>(asList("password", "auth")), config.redactionExcludedIdentifiers());
    assertEquals("com.example.*", config.redactedTypes());
    assertEquals(0, config.localVarHoistingLevel());
    assertFalse(config.sourceFileTrackingEnabled());
    assertTrue(config.synchronousSourceFileTrackingEnabled());
  }

  @TableTest({
    "scenario                | flushInterval | intervalSeconds | expected",
    "default                 |               |                 | 0       ",
    "flush interval          | 234           |                 | 234     ",
    "interval in seconds     |               | 1.5             | 1500    ",
    "seconds win             | 234           | 0.1             | 100     ",
    "invalid seconds skipped | 234           | fast            | 234     ",
    "blank seconds skipped   | 234           | ' '             | 234     "
  })
  void readsTheUploadFlushInterval(
      @Nullable String flushInterval, @Nullable String intervalSeconds, int expected) {
    DynamicInstrumentationConfig config =
        TestConfigs.create(
            DYNAMIC_INSTRUMENTATION_CONFIG_DESC,
            "DD_DYNAMIC_INSTRUMENTATION_UPLOAD_FLUSH_INTERVAL",
            flushInterval,
            "DD_DYNAMIC_INSTRUMENTATION_UPLOAD_INTERVAL_SECONDS",
            intervalSeconds);

    assertEquals(expected, config.uploadFlushInterval());
  }

  @TableTest({
    "scenario              | timeout | legacyTimeout | expected",
    "default               |         |               | 100     ",
    "key                   | 200     |               | 200     ",
    "legacy alias          |         | 300           | 300     ",
    "key wins on the alias | 200     | 300           | 200     "
  })
  void readsTheCaptureTimeout(
      @Nullable String timeout, @Nullable String legacyTimeout, int expected) {
    DynamicInstrumentationConfig config =
        TestConfigs.create(
            DYNAMIC_INSTRUMENTATION_CONFIG_DESC,
            "DD_DYNAMIC_INSTRUMENTATION_CAPTURE_TIMEOUT_MS",
            timeout,
            "DD_DYNAMIC_INSTRUMENTATION_CAPTURE_TIMEOUT",
            legacyTimeout);

    assertEquals(expected, config.captureTimeout());
  }

  @TableTest({
    "scenario      | value     | expected",
    "blank         | ' '       | []      ",
    "trimmed items | ' a , b ' | [a, b]  ",
    "duplicates    | 'a,b,a'   | [a, b]  "
  })
  void splitsTheRedactionExcludedIdentifiers(String value, List<String> expected) {
    DynamicInstrumentationConfig config =
        TestConfigs.create(
            DYNAMIC_INSTRUMENTATION_CONFIG_DESC,
            "DD_DYNAMIC_INSTRUMENTATION_REDACTION_EXCLUDED_IDENTIFIERS",
            value);

    assertEquals(new LinkedHashSet<>(expected), config.redactionExcludedIdentifiers());
  }

  @Test
  void holdsOnlyRuntimeSettings() {
    DynamicInstrumentationConfig config =
        TestConfigs.builder().buildTime().build().load(DYNAMIC_INSTRUMENTATION_CONFIG_DESC);

    assertRuntimeKeyAtBuildTime(
        "DynamicInstrumentationConfig.enabled()",
        "DD_DYNAMIC_INSTRUMENTATION_ENABLED",
        config::enabled);
    assertRuntimeKeyAtBuildTime(
        "DynamicInstrumentationConfig.configuredUploadIntervalSeconds()",
        "DD_DYNAMIC_INSTRUMENTATION_UPLOAD_INTERVAL_SECONDS",
        config::uploadFlushInterval);
  }
}
