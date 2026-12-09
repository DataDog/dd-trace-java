package datadog.trace.api.profiling;

import static datadog.config.test.ConfigAssertions.assertRuntimeKeyAtBuildTime;
import static datadog.trace.api.profiling.DatadogProfilerConfig.DATADOG_PROFILER_CONFIG_DESC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.test.TestConfigs;
import javax.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class DatadogProfilerConfigTest {
  @Test
  void readsDeclaredDefaults() {
    DatadogProfilerConfig config = TestConfigs.create(DATADOG_PROFILER_CONFIG_DESC);

    assertEquals(DatadogProfilerEnvironment.isSafe(), config.configuredEnabled());
    assertTrue(config.cpuEnabled());
    assertEquals(10, config.cpuInterval());
    assertNull(config.libPath());
    assertNull(config.scratch());
    assertNull(config.profilerOptions());
    assertNull(config.schedulingEvent());
    assertEquals(-1, config.schedulingEventInterval());
    assertNull(config.configuredWallEnabled());
    assertTrue(config.wallEnabled(true));
    assertFalse(config.wallEnabled(false));
    assertEquals(50, config.wallInterval());
    assertTrue(config.wallCollapsing());
    assertTrue(config.wallContextFilter());
    assertEquals(256 * 1024, config.allocationInterval());
    assertTrue(config.liveHeapEnabled(true));
    assertFalse(config.liveHeapEnabled(false));
    assertTrue(config.liveHeapTrackSizeEnabled());
    assertEquals(50, config.liveHeapSamplePercent());
    assertNull(config.configuredLiveHeapInterval());
    assertEquals(42L, config.liveHeapInterval(42L));
    assertEquals(1024, config.liveHeapCapacity());
    assertFalse(config.nativeMemoryEnabled());
    assertEquals(512 * 1024, config.nativeMemoryInterval());
    assertFalse(config.nativeSocketEnabled());
    assertNull(config.nativeSocketInterval());
    assertEquals(20, config.safeMode());
    assertEquals("vm", config.cstack());
    assertTrue(config.lineNumbers());
    assertEquals("NONE", config.logLevel());
    assertFalse(config.jmethodIdOptimEnabled());
    assertFalse(config.configuredAllocationEnabled());
    assertNull(config.configuredStackDepth());
    assertFalse(config.trackGenerations());
  }

  @Test
  void readsConfiguredValues() {
    DatadogProfilerConfig config =
        TestConfigs.builder()
            .set("DD_PROFILING_DDPROF_ENABLED", "true")
            .set("DD_PROFILING_DDPROF_CPU_ENABLED", "false")
            .set("DD_PROFILING_DDPROF_CPU_INTERVAL_MS", "7")
            .set("DD_PROFILING_DDPROF_DEBUG_LIB", "/tmp/libjavaProfiler.so")
            .set("DD_PROFILING_DDPROF_SCRATCH", "/tmp/scratch")
            .set("DD_PROFILING_EXPERIMENTAL_DDPROF_OPTIONS", "cpu=7m")
            .set("DD_PROFILING_EXPERIMENTAL_DDPROF_SCHEDULING_EVENT", "cycles")
            .set("DD_PROFILING_EXPERIMENTAL_DDPROF_SCHEDULING_EVENT_INTERVAL", "1000")
            .set("DD_PROFILING_DDPROF_WALL_ENABLED", "false")
            .set("DD_PROFILING_DDPROF_WALL_INTERVAL_MS", "77")
            .set("DD_PROFILING_DDPROF_WALL_COLLAPSING", "false")
            .set("DD_PROFILING_DDPROF_WALL_CONTEXT_FILTER", "false")
            .set("DD_PROFILING_DDPROF_ALLOC_INTERVAL", "1024")
            .set("DD_PROFILING_DDPROF_LIVEHEAP_ENABLED", "true")
            .set("DD_PROFILING_DDPROF_LIVEHEAP_TRACK_SIZE_ENABLED", "false")
            .set("DD_PROFILING_DDPROF_LIVEHEAP_SAMPLE_PERCENT", "20")
            .set("DD_PROFILING_DDPROF_LIVEHEAP_INTERVAL", "4096")
            .set("DD_PROFILING_DDPROF_LIVEHEAP_CAPACITY", "99999")
            .set("DD_PROFILING_EXPERIMENTAL_DDPROF_NATIVEMEM_ENABLED", "true")
            .set("DD_PROFILING_EXPERIMENTAL_DDPROF_NATIVEMEM_INTERVAL", "2048")
            .set("DD_PROFILING_EXPERIMENTAL_DDPROF_NATIVESOCKET_ENABLED", "true")
            .set("DD_PROFILING_EXPERIMENTAL_DDPROF_NATIVESOCKET_INTERVAL", "100us")
            .set("DD_PROFILING_DDPROF_SAFEMODE", "4")
            .set("DD_PROFILING_DDPROF_CSTACK", "dwarf")
            .set("DD_PROFILING_DDPROF_LINENUMBERS", "false")
            .set("DD_PROFILING_DDPROF_LOGLEVEL", "DEBUG")
            .set("DD_PROFILING_EXPERIMENTAL_DDPROF_JMETHODID_OPTIM_ENABLED", "true")
            .set("DD_PROFILING_DDPROF_ALLOC_ENABLED", "true")
            .set("DD_PROFILING_DDPROF_STACKDEPTH", "1024")
            .set("DD_PROFILING_HEAP_TRACK_GENERATIONS", "true")
            .build()
            .load(DATADOG_PROFILER_CONFIG_DESC);

    assertTrue(config.configuredEnabled());
    assertFalse(config.cpuEnabled());
    assertEquals(7, config.cpuInterval());
    assertEquals("/tmp/libjavaProfiler.so", config.libPath());
    assertEquals("/tmp/scratch", config.scratch());
    assertEquals("cpu=7m", config.profilerOptions());
    assertEquals("cycles", config.schedulingEvent());
    assertEquals(1000, config.schedulingEventInterval());
    assertEquals(false, config.configuredWallEnabled());
    assertFalse(config.wallEnabled(true));
    assertEquals(77, config.wallInterval());
    assertFalse(config.wallCollapsing());
    assertFalse(config.wallContextFilter());
    assertEquals(1024, config.allocationInterval());
    assertTrue(config.liveHeapEnabled(false));
    assertFalse(config.liveHeapTrackSizeEnabled());
    assertEquals(20, config.liveHeapSamplePercent());
    assertEquals(4096L, config.liveHeapInterval(42L));
    assertEquals(DatadogProfilerConfig.MAX_LIVE_HEAP_CAPACITY, config.liveHeapCapacity());
    assertTrue(config.nativeMemoryEnabled());
    assertEquals(2048, config.nativeMemoryInterval());
    assertTrue(config.nativeSocketEnabled());
    assertEquals("100us", config.nativeSocketInterval());
    assertEquals(4, config.safeMode());
    assertEquals("dwarf", config.cstack());
    assertFalse(config.lineNumbers());
    assertEquals("DEBUG", config.logLevel());
    assertTrue(config.jmethodIdOptimEnabled());
    assertTrue(config.configuredAllocationEnabled());
    assertEquals("1024", config.configuredStackDepth());
    assertTrue(config.trackGenerations());
  }

  @Test
  void legacyAsyncKeysApplyWhenSet() {
    DatadogProfilerConfig config =
        TestConfigs.builder()
            .set("DD_PROFILING_ASYNC_CPU_ENABLED", "false")
            .set("DD_PROFILING_ASYNC_CPU_INTERVAL_MS", "8")
            .set("DD_PROFILING_EXPERIMENTAL_ASYNC_SCHEDULING_EVENT", "instructions")
            .set("DD_PROFILING_EXPERIMENTAL_ASYNC_SCHEDULING_EVENT_INTERVAL", "500")
            .set("DD_PROFILING_ASYNC_WALL_ENABLED", "false")
            .set("DD_PROFILING_ASYNC_WALL_INTERVAL_MS", "88")
            .set("DD_PROFILING_ASYNC_WALL_COLLAPSING", "false")
            .set("DD_PROFILING_ASYNC_WALL_CONTEXT_FILTER", "false")
            .set("DD_PROFILING_ASYNC_ALLOC_INTERVAL", "2048")
            .set("DD_PROFILING_ASYNC_LIVEHEAP_ENABLED", "false")
            .set("DD_PROFILING_ASYNC_LIVEHEAP_TRACK_SIZE_ENABLED", "false")
            .set("DD_PROFILING_ASYNC_LIVEHEAP_SAMPLE_PERCENT", "30")
            .set("DD_PROFILING_ASYNC_LIVEHEAP_INTERVAL", "8192")
            .set("DD_PROFILING_ASYNC_LIVEHEAP_CAPACITY", "-5")
            .set("DD_PROFILING_ASYNC_SAFEMODE", "8")
            .set("DD_PROFILING_ASYNC_CSTACK", "fp")
            .set("DD_PROFILING_ASYNC_LINENUMBERS", "false")
            .set("DD_PROFILING_ASYNC_LOGLEVEL", "WARN")
            .set("DD_PROFILING_EXPERIMENTAL_ASYNC_JMETHODID_OPTIM_ENABLED", "true")
            .build()
            .load(DATADOG_PROFILER_CONFIG_DESC);

    assertFalse(config.cpuEnabled());
    assertEquals(8, config.cpuInterval());
    assertEquals("instructions", config.schedulingEvent());
    assertEquals(500, config.schedulingEventInterval());
    assertFalse(config.wallEnabled(true));
    assertEquals(88, config.wallInterval());
    assertFalse(config.wallCollapsing());
    assertFalse(config.wallContextFilter());
    assertEquals(2048, config.allocationInterval());
    assertFalse(config.liveHeapEnabled(true));
    assertFalse(config.liveHeapTrackSizeEnabled());
    assertEquals(30, config.liveHeapSamplePercent());
    assertEquals(8192L, config.liveHeapInterval(42L));
    assertEquals(0, config.liveHeapCapacity());
    assertEquals(8, config.safeMode());
    assertEquals("fp", config.cstack());
    assertFalse(config.lineNumbers());
    assertEquals("WARN", config.logLevel());
    assertTrue(config.jmethodIdOptimEnabled());
  }

  @TableTest({
    "scenario     | ddprof | async | expected",
    "ddprof wins  | true   | false | true    ",
    "async unset  | false  |       | false   ",
    "ddprof unset |        | true  | true    "
  })
  void prefersTheDdprofKeysWithoutDefault(
      @Nullable String ddprof, @Nullable String async, boolean expected) {
    DatadogProfilerConfig config =
        TestConfigs.create(
            DATADOG_PROFILER_CONFIG_DESC,
            "DD_PROFILING_DDPROF_LIVEHEAP_ENABLED",
            ddprof,
            "DD_PROFILING_ASYNC_LIVEHEAP_ENABLED",
            async);

    assertEquals(expected, config.liveHeapEnabled(!expected));
  }

  @TableTest({
    "scenario     | ddprof | async | expected",
    "ddprof wins  | 4      | 8     | 4       ",
    "async unset  | 4      |       | 4       ",
    "ddprof unset |        | 8     | 8       ",
    "both unset   |        |       | 10      "
  })
  void prefersTheDdprofKeysOverTheAsyncKeys(
      @Nullable String ddprof, @Nullable String async, int expected) {
    DatadogProfilerConfig config =
        TestConfigs.create(
            DATADOG_PROFILER_CONFIG_DESC,
            "DD_PROFILING_DDPROF_CPU_INTERVAL_MS",
            ddprof,
            "DD_PROFILING_ASYNC_CPU_INTERVAL_MS",
            async);

    assertEquals(expected, config.cpuInterval());
  }

  @Test
  void readsTheDeprecatedMemleakAliases() {
    DatadogProfilerConfig config =
        TestConfigs.builder()
            .set("DD_PROFILING_DDPROF_MEMLEAK_ENABLED", "true")
            .set("DD_PROFILING_DDPROF_MEMLEAK_INTERVAL", "1234")
            .set("DD_PROFILING_DDPROF_MEMLEAK_CAPACITY", "12")
            .build()
            .load(DATADOG_PROFILER_CONFIG_DESC);

    assertTrue(config.liveHeapEnabled(false));
    assertEquals(1234L, config.liveHeapInterval(42L));
    assertEquals(12, config.liveHeapCapacity());
  }

  @Test
  void readsOnlyTheWallClockSwitchAtBuildTime() {
    DatadogProfilerConfig config =
        TestConfigs.builder()
            .set("DD_PROFILING_DDPROF_WALL_ENABLED", "false")
            .buildTime()
            .build()
            .load(DATADOG_PROFILER_CONFIG_DESC);

    assertEquals(false, config.configuredWallEnabled());
    assertRuntimeKeyAtBuildTime(
        "DatadogProfilerConfig.configuredEnabled()",
        "DD_PROFILING_DDPROF_ENABLED",
        config::configuredEnabled);
    assertRuntimeKeyAtBuildTime(
        "DatadogProfilerConfig.ddprofCpuEnabled()",
        "DD_PROFILING_DDPROF_CPU_ENABLED",
        config::cpuEnabled);
  }

  @Test
  void parsesIntegersAndLongsDeclaredAsStrings() {
    assertEquals(12, new DatadogProfilerConfig.IntegerParser().parse(" 12 "));
    assertEquals(34L, new DatadogProfilerConfig.LongParser().parse(" 34 "));
  }
}
