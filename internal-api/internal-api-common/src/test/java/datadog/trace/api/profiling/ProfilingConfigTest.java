package datadog.trace.api.profiling;

import static datadog.config.test.ConfigAssertions.assertRuntimeKeyAtBuildTime;
import static datadog.trace.api.profiling.ProfilingConfig.PROFILING_CONFIG_DESC;
import static java.util.Collections.emptyMap;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.test.TestConfigs;
import javax.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class ProfilingConfigTest {
  @Test
  void readsDeclaredDefaults() {
    ProfilingConfig config = TestConfigs.create(PROFILING_CONFIG_DESC);

    assertEquals("false", config.configuredEnabled());
    assertEquals(ProfilingEnablement.DISABLED, config.enablement());
    assertFalse(config.directAllocationEnabled());
    assertFalse(config.agentless());
    assertNull(config.url());
    assertEquals(emptyMap(), config.tags());
    assertEquals(10, config.startDelay());
    assertFalse(config.configuredStartForceFirst());
    assertFalse(config.startForceFirst());
    assertEquals(60, config.uploadPeriod());
    assertNull(config.templateOverrideFile());
    assertEquals(30, config.uploadTimeout());
    assertEquals("zstd", config.uploadCompression());
    assertNull(config.proxyHost());
    assertEquals(8080, config.proxyPort());
    assertNull(config.proxyUsername());
    assertNull(config.proxyPassword());
    assertEquals(10_000, config.exceptionSampleLimit());
    assertFalse(config.backpressureSamplingEnabled());
    assertEquals(2_000, config.directAllocationSampleLimit());
    assertEquals(50, config.exceptionHistogramTopItems());
    assertEquals(10_000, config.exceptionHistogramMaxCollectionSize());
    assertTrue(config.excludeAgentThreads());
    assertTrue(config.exceptionRecordMessage());
    assertFalse(config.uploadSummaryOn413Enabled());
    assertTrue(config.timelineEventsEnabled());
    assertEquals(System.getProperty("java.io.tmpdir"), config.tempDir());
  }

  @Test
  void readsConfiguredValues() {
    ProfilingConfig config =
        TestConfigs.builder()
            .set("DD_PROFILING_ENABLED", "true")
            .set("DD_PROFILING_DIRECTALLOCATION_ENABLED", "true")
            .set("DD_PROFILING_AGENTLESS", "true")
            .set("DD_PROFILING_URL", "http://profiles.example")
            .set("DD_PROFILING_TAGS", "team:profiling")
            .set("DD_PROFILING_START_DELAY", "3")
            .set("DD_PROFILING_START_FORCE_FIRST", "true")
            .set("DD_PROFILING_UPLOAD_PERIOD", "20")
            .set("DD_PROFILING_JFR_TEMPLATE_OVERRIDE_FILE", "/tmp/override.jfp")
            .set("DD_PROFILING_UPLOAD_TIMEOUT", "5")
            .set("DD_PROFILING_DEBUG_UPLOAD_COMPRESSION", "lz4")
            .set("DD_PROFILING_PROXY_HOST", "proxy.example")
            .set("DD_PROFILING_PROXY_PORT", "3128")
            .set("DD_PROFILING_PROXY_USERNAME", "user")
            .set("DD_PROFILING_PROXY_PASSWORD", "secret")
            .set("DD_PROFILING_EXCEPTION_SAMPLE_LIMIT", "100")
            .set("DD_PROFILING_BACKPRESSURE_SAMPLING_ENABLED", "true")
            .set("DD_PROFILING_DIRECT_ALLOCATION_SAMPLE_LIMIT", "200")
            .set("DD_PROFILING_EXCEPTION_HISTOGRAM_TOP_ITEMS", "7")
            .set("DD_PROFILING_EXCEPTION_HISTOGRAM_MAX_COLLECTION_SIZE", "70")
            .set("DD_PROFILING_EXCLUDE_AGENT_THREADS", "false")
            .set("DD_PROFILING_EXCEPTION_RECORD_MESSAGE", "false")
            .set("DD_PROFILING_UPLOAD_SUMMARY_ON_413", "true")
            .set("DD_PROFILING_TIMELINE_EVENTS_ENABLED", "false")
            .set("DD_PROFILING_TEMPDIR", "/var/tmp")
            .build()
            .load(PROFILING_CONFIG_DESC);

    assertEquals(ProfilingEnablement.ENABLED, config.enablement());
    assertTrue(config.directAllocationEnabled());
    assertTrue(config.agentless());
    assertEquals("http://profiles.example", config.url());
    assertEquals(singletonMap("team", "profiling"), config.tags());
    assertEquals(3, config.startDelay());
    assertTrue(config.startForceFirst());
    assertEquals(20, config.uploadPeriod());
    assertEquals("/tmp/override.jfp", config.templateOverrideFile());
    assertEquals(5, config.uploadTimeout());
    assertEquals("lz4", config.uploadCompression());
    assertEquals("proxy.example", config.proxyHost());
    assertEquals(3128, config.proxyPort());
    assertEquals("user", config.proxyUsername());
    assertEquals("secret", config.proxyPassword());
    assertEquals(100, config.exceptionSampleLimit());
    assertTrue(config.backpressureSamplingEnabled());
    assertEquals(200, config.directAllocationSampleLimit());
    assertEquals(7, config.exceptionHistogramTopItems());
    assertEquals(70, config.exceptionHistogramMaxCollectionSize());
    assertFalse(config.excludeAgentThreads());
    assertFalse(config.exceptionRecordMessage());
    assertTrue(config.uploadSummaryOn413Enabled());
    assertFalse(config.timelineEventsEnabled());
    assertEquals("/var/tmp", config.tempDir());
    assertTrue(config.toString().contains("DD_PROFILING_PROXY_PASSWORD=****"));
    assertFalse(config.toString().contains("secret"));
  }

  @Test
  void readsDeprecatedUploadCompression() {
    ProfilingConfig config =
        TestConfigs.create(PROFILING_CONFIG_DESC, "DD_PROFILING_UPLOAD_COMPRESSION", "gzip");

    assertEquals("gzip", config.uploadCompression());
  }

  @TableTest({
    "scenario | value    | expected",
    "unset    |          | DISABLED",
    "true     | true     | ENABLED ",
    "one      | 1        | ENABLED ",
    "auto     | AUTO     | AUTO    ",
    "armed    | armed    | ARMED   ",
    "false    | false    | DISABLED",
    "invalid  | anything | DISABLED"
  })
  void derivesEnablement(@Nullable String value, ProfilingEnablement expected) {
    ProfilingConfig config =
        TestConfigs.create(PROFILING_CONFIG_DESC, "DD_PROFILING_ENABLED", value);

    assertEquals(expected, config.enablement());
  }

  @TableTest({
    "scenario     | enabled | delay | forceFirst | expectedDelay | expectedForceFirst",
    "manual       | true    | 3     | true       | 3             | true              ",
    "auto         | auto    | 3     | true       | 10            | false             ",
    "auto default | auto    |       |            | 10            | false             "
  })
  void ignoresStartSettingsWhenAutomatic(
      String enabled,
      @Nullable String delay,
      @Nullable String forceFirst,
      int expectedDelay,
      boolean expectedForceFirst) {
    ProfilingConfig config =
        TestConfigs.create(
            PROFILING_CONFIG_DESC,
            "DD_PROFILING_ENABLED",
            enabled,
            "DD_PROFILING_START_DELAY",
            delay,
            "DD_PROFILING_START_FORCE_FIRST",
            forceFirst);

    assertEquals(expectedDelay, config.startDelay());
    assertEquals(expectedForceFirst, config.startForceFirst());
    assertEquals(forceFirst != null, config.configuredStartForceFirst());
  }

  @Test
  void readsOnlyTheActivationAtBuildTime() {
    ProfilingConfig config =
        TestConfigs.builder()
            .set("DD_PROFILING_ENABLED", "true")
            .set("DD_PROFILING_DIRECTALLOCATION_ENABLED", "true")
            .buildTime()
            .build()
            .load(PROFILING_CONFIG_DESC);

    assertEquals(ProfilingEnablement.ENABLED, config.enablement());
    assertTrue(config.directAllocationEnabled());
    assertFalse(config.backpressureSamplingEnabled());
    assertRuntimeKeyAtBuildTime(
        "ProfilingConfig.uploadPeriod()", "DD_PROFILING_UPLOAD_PERIOD", config::uploadPeriod);
    assertRuntimeKeyAtBuildTime(
        "ProfilingConfig.configuredStartDelay()", "DD_PROFILING_START_DELAY", config::startDelay);
  }
}
