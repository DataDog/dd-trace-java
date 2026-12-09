package datadog.trace.api.profiling;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_JFR_REPOSITORY_BASE_DEFAULT;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_JFR_REPOSITORY_MAXSIZE_DEFAULT;
import static datadog.trace.api.profiling.JfrProfilerConfig.JFR_PROFILER_CONFIG_DESC;
import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.test.TestConfigs;
import org.junit.jupiter.api.Test;

class JfrProfilerConfigTest {
  @Test
  void readsDeclaredDefaults() {
    JfrProfilerConfig config = TestConfigs.create(JFR_PROFILER_CONFIG_DESC);

    assertFalse(config.disabled());
    assertEquals(PROFILING_JFR_REPOSITORY_BASE_DEFAULT, config.repositoryBase());
    assertEquals(PROFILING_JFR_REPOSITORY_MAXSIZE_DEFAULT, config.repositoryMaxSize());
    assertEquals(emptyList(), config.enabledEvents());
    assertEquals(emptyList(), config.disabledEvents());
    assertFalse(config.heapHistogramEnabled());
    assertEquals("aftergc", config.heapHistogramMode());
    assertFalse(config.smapCollectionEnabled());
    assertFalse(config.smapAggregationEnabled());
  }

  @Test
  void readsConfiguredValues() {
    JfrProfilerConfig config =
        TestConfigs.builder()
            .set("DD_PROFILING_DEBUG_JFR_DISABLED", "true")
            .set("DD_PROFILING_JFR_REPOSITORY_BASE", "/var/jfr")
            .set("DD_PROFILING_JFR_REPOSITORY_MAXSIZE", "1024")
            .set("DD_PROFILING_ENABLED_EVENTS", "jdk.ThreadSleep,, jdk.FileRead")
            .set("DD_PROFILING_DISABLED_EVENTS", "jdk.ExecutionSample,")
            .set("DD_PROFILING_HEAP_HISTOGRAM_ENABLED", "true")
            .set("DD_PROFILING_HEAP_HISTOGRAM_MODE", "periodic")
            .set("DD_PROFILING_SMAP_COLLECTION_ENABLED", "true")
            .set("DD_PROFILING_SMAP_AGGREGATION_ENABLED", "true")
            .build()
            .load(JFR_PROFILER_CONFIG_DESC);

    assertTrue(config.disabled());
    assertEquals("/var/jfr", config.repositoryBase());
    assertEquals(1024, config.repositoryMaxSize());
    assertEquals(asList("jdk.ThreadSleep", "jdk.FileRead"), config.enabledEvents());
    assertEquals(singletonList("jdk.ExecutionSample"), config.disabledEvents());
    assertTrue(config.heapHistogramEnabled());
    assertEquals("periodic", config.heapHistogramMode());
    assertTrue(config.smapCollectionEnabled());
    assertTrue(config.smapAggregationEnabled());
  }
}
