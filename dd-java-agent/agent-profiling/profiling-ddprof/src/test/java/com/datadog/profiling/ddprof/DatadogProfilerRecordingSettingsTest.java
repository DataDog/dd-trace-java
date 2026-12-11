package com.datadog.profiling.ddprof;

import static com.datadog.profiling.ddprof.DdprofTestConfigs.ddprof;
import static com.datadog.profiling.ddprof.DdprofTestConfigs.profiling;
import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.datadog.profiling.ddprof.DatadogProfiler.RecordingSettings;
import com.datadog.profiling.utils.ProfilingMode;
import datadog.trace.api.config.ProfilingConfig;
import datadog.trace.api.profiling.DatadogProfilerConfig;
import datadog.trace.bootstrap.config.provider.ConfigProvider;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.EnumMap;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/** Builds start commands from settings only, so it doesn't need the native profiler. */
class DatadogProfilerRecordingSettingsTest {
  private static final Path FILE = Paths.get("/tmp/dd-profiler-test.jfr");

  /**
   * The settings keep a copy of the mode overrides: a caller that changes its map and passes it
   * again gets the settings of its new overrides, not the last ones.
   */
  @Test
  void reusedOverridesThatChangedAreNotTakenForTheLastOnes() {
    Config cpu = config(true, false, null, null);
    Map<ProfilingMode, Boolean> overrides = new EnumMap<>(ProfilingMode.class);
    overrides.put(ProfilingMode.CPU, false);
    RecordingSettings disabled = of(cpu, overrides);

    overrides.put(ProfilingMode.CPU, true);
    RecordingSettings enabled = of(cpu, overrides);

    assertTrue(enabled.configuredProfilingModes.contains(ProfilingMode.CPU));
    // the earlier settings don't change with the map
    assertFalse(disabled.configuredProfilingModes.contains(ProfilingMode.CPU));
    assertEquals(false, disabled.modeOverrides.get(ProfilingMode.CPU));
  }

  @Test
  void modesFollowConfig() {
    RecordingSettings cpuOnly = from(config(true, false, null, null));
    assertTrue(cpuOnly.profilingModes.contains(ProfilingMode.CPU));
    assertFalse(cpuOnly.profilingModes.contains(ProfilingMode.WALL));

    RecordingSettings wallOnly = from(config(false, true, null, null));
    assertFalse(wallOnly.profilingModes.contains(ProfilingMode.CPU));
    assertTrue(wallOnly.profilingModes.contains(ProfilingMode.WALL));
  }

  @Test
  void settingsOfTheLastConfigAreNotComputedAgain() {
    Config cpu = config(true, false, null, null);
    Config wall = config(false, true, null, null);

    RecordingSettings cpuSettings = of(cpu, emptyMap());
    assertSame(cpuSettings, of(cpu, emptyMap()));

    RecordingSettings wallSettings = of(wall, emptyMap());
    assertTrue(wallSettings.profilingModes.contains(ProfilingMode.WALL));
    assertNotSame(cpuSettings, of(cpu, emptyMap()), "only the last config is kept");
  }

  @Test
  void commandFollowsSettings() {
    String cpuCommand =
        DatadogProfiler.cmdStartProfiling(from(config(true, false, "20", null)), emptyList(), FILE);
    assertTrue(cpuCommand.startsWith("start,jfr,file=" + FILE.toAbsolutePath()), cpuCommand);
    assertTrue(cpuCommand.contains(",cpu=20m"), cpuCommand);
    assertFalse(cpuCommand.contains(",wall="), cpuCommand);

    String wallCommand =
        DatadogProfiler.cmdStartProfiling(from(config(false, true, null, "77")), emptyList(), FILE);
    assertTrue(wallCommand.contains(",wall=~77m"), wallCommand);
    assertFalse(wallCommand.contains(",cpu="), wallCommand);
  }

  @Test
  void contextAttributesArePassedAsGiven() {
    String command =
        DatadogProfiler.cmdStartProfiling(
            from(config(true, false, null, null)), asList("foo", "bar"), FILE);
    assertTrue(command.contains(",attributes=foo;bar,"), command);
  }

  @Test
  void profilerOptionsOverrideDerivedOptionsAndAddModes() {
    Properties props = baseProps(true, true);
    props.put(ProfilingConfig.PROFILING_DATADOG_PROFILER_OPTIONS, "cpu=7m,nativemem=131072");
    RecordingSettings settings = settings(props);

    String command = DatadogProfiler.cmdStartProfiling(settings, emptyList(), FILE);

    assertTrue(command.startsWith("start,jfr,file=" + FILE.toAbsolutePath()), command);
    // the explicit cpu option replaces the derived one rather than adding to it
    assertEquals(command.lastIndexOf(",cpu=7m"), command.indexOf(",cpu="), command);
    assertTrue(command.contains(",wall="), command);
    assertTrue(command.endsWith(",cpu=7m,nativemem=131072"), command);
    // nativemem only comes from the options: in effect, but not derived from the flags
    assertTrue(settings.profilingModes.contains(ProfilingMode.NATIVEMEM));
    assertFalse(settings.configuredProfilingModes.contains(ProfilingMode.NATIVEMEM));
  }

  @Test
  void eventOptionReplacesDerivedCpuOptionButKeepsCpuMode() {
    RecordingSettings settings = settings(withOptions(baseProps(true, false), "event=cycles"));

    String command = DatadogProfiler.cmdStartProfiling(settings, emptyList(), FILE);

    assertFalse(command.contains(",cpu="), command);
    assertTrue(command.endsWith(",event=cycles"), command);
    assertTrue(settings.profilingModes.contains(ProfilingMode.CPU));
  }

  @Test
  void noopEventDisablesCpuModeInEffectOnly() {
    Properties props = baseProps(true, false);
    props.put(ProfilingConfig.PROFILING_DATADOG_PROFILER_SCHEDULING_EVENT, "cycles");
    RecordingSettings settings = settings(withOptions(props, "event=noop"));

    String command = DatadogProfiler.cmdStartProfiling(settings, emptyList(), FILE);

    assertFalse(command.contains(",event=cycles"), command);
    assertTrue(command.endsWith(",event=noop"), command);
    // cpu is still enabled by the flags, which is what shapes the derived command, but no
    // longer in effect
    assertTrue(settings.configuredProfilingModes.contains(ProfilingMode.CPU));
    assertFalse(settings.profilingModes.contains(ProfilingMode.CPU));
  }

  @Test
  void modesImpliedByProfilerOptionsCountAsEnabled() {
    Properties none = baseProps(false, false);
    assertFalse(anyProfilingModeEnabled(config(none), emptyMap()));

    // nothing is enabled by the flags, but the options turn wall on
    assertTrue(anyProfilingModeEnabled(config(withOptions(none, "wall=50m")), emptyMap()));
  }

  @Test
  void settingsWithoutProfilerOptionsAreUnaffected() {
    RecordingSettings settings = settings(baseProps(true, false));

    assertEquals(settings.configuredProfilingModes, settings.profilingModes);
    assertFalse(
        DatadogProfiler.cmdStartProfiling(settings, emptyList(), FILE).contains(",nativemem="));
  }

  @Test
  void modeOverridesSwitchModesOverTheConfig() {
    Map<ProfilingMode, Boolean> overrides = new EnumMap<>(ProfilingMode.class);
    overrides.put(ProfilingMode.CPU, false);
    overrides.put(ProfilingMode.WALL, true);

    RecordingSettings settings = from(config(baseProps(true, false)), overrides);
    String command = DatadogProfiler.cmdStartProfiling(settings, emptyList(), FILE);

    assertFalse(settings.configuredProfilingModes.contains(ProfilingMode.CPU));
    assertTrue(settings.configuredProfilingModes.contains(ProfilingMode.WALL));
    assertFalse(command.contains(",cpu="), command);
    assertTrue(command.contains(",wall="), command);
  }

  @Test
  void settingsAreComputedAgainForOtherModeOverrides() {
    Config config = config(baseProps(true, false));

    RecordingSettings local = of(config, emptyMap());
    RecordingSettings overridden = of(config, singletonMap(ProfilingMode.CPU, false));

    assertNotSame(local, overridden);
    assertFalse(overridden.profilingModes.contains(ProfilingMode.CPU));
    assertSame(overridden, of(config, singletonMap(ProfilingMode.CPU, false)));
  }

  @Test
  void liveHeapSizeFollowsLiveHeapProfilingUnlessOverridden() {
    RecordingSettings settings =
        from(config(baseProps(false, false)), singletonMap(ProfilingMode.MEMLEAK, true));

    // the size of the live heap is tracked by default
    assertTrue(settings.configuredProfilingModes.contains(ProfilingMode.LIVEHEAP_SIZE));
    String command = DatadogProfiler.cmdStartProfiling(settings, emptyList(), FILE);
    assertTrue(command.contains("b:L:"), command);
  }

  @Test
  void liveHeapSizeTrackingFollowsTheConfigUnlessOverridden() {
    Properties props = baseProps(false, false);
    props.put(ProfilingConfig.PROFILING_DATADOG_PROFILER_LIVEHEAP_TRACK_HEAPSIZE, "false");

    RecordingSettings settings = from(config(props), singletonMap(ProfilingMode.MEMLEAK, true));

    assertFalse(settings.configuredProfilingModes.contains(ProfilingMode.LIVEHEAP_SIZE));
    String command = DatadogProfiler.cmdStartProfiling(settings, emptyList(), FILE);
    assertTrue(command.contains("b:l:"), command);
  }

  @Test
  void liveHeapSizeSwitchedOffKeepsLiveHeapProfilingWithoutTheSize() {
    Map<ProfilingMode, Boolean> overrides = new EnumMap<>(ProfilingMode.class);
    overrides.put(ProfilingMode.MEMLEAK, true);
    overrides.put(ProfilingMode.LIVEHEAP_SIZE, false);

    RecordingSettings settings = from(config(baseProps(false, false)), overrides);

    String command = DatadogProfiler.cmdStartProfiling(settings, emptyList(), FILE);
    assertTrue(command.contains("b:l:"), command);
  }

  @Test
  void liveHeapSizeSwitchedOnEnablesLiveHeapProfiling() {
    Map<ProfilingMode, Boolean> overrides = new EnumMap<>(ProfilingMode.class);
    overrides.put(ProfilingMode.MEMLEAK, false);
    overrides.put(ProfilingMode.LIVEHEAP_SIZE, true);

    RecordingSettings settings = from(config(baseProps(false, false)), overrides);

    // the profiler has no size-only mode: the live heap objects are sampled too
    assertFalse(settings.configuredProfilingModes.contains(ProfilingMode.MEMLEAK));
    String command = DatadogProfiler.cmdStartProfiling(settings, emptyList(), FILE);
    assertTrue(command.contains("b:L:"), command);
    assertTrue(anyProfilingModeEnabled(config(baseProps(false, false)), overrides));
  }

  @Test
  void liveHeapSwitchedOffDoesNotTrackItsSize() {
    RecordingSettings settings =
        from(config(baseProps(false, false)), singletonMap(ProfilingMode.MEMLEAK, false));

    assertFalse(settings.configuredProfilingModes.contains(ProfilingMode.LIVEHEAP_SIZE));
    assertFalse(
        DatadogProfiler.cmdStartProfiling(settings, emptyList(), FILE).contains(",memory="));
  }

  @Test
  void liveHeapSizeProfilerOptionEnablesTheMode() {
    RecordingSettings settings =
        settings(withOptions(baseProps(false, false), "memory=524288b:L:0.10"));

    assertTrue(settings.profilingModes.contains(ProfilingMode.MEMLEAK));
    assertTrue(settings.profilingModes.contains(ProfilingMode.LIVEHEAP_SIZE));
  }

  @Test
  void liveHeapProfilerOptionWithoutSizeDoesNotEnableTheMode() {
    RecordingSettings settings =
        settings(withOptions(baseProps(false, false), "memory=524288b:l:0.10"));

    assertTrue(settings.profilingModes.contains(ProfilingMode.MEMLEAK));
    assertFalse(settings.profilingModes.contains(ProfilingMode.LIVEHEAP_SIZE));
  }

  /** Flags that leave only cpu and/or wall potentially enabled, whatever the JVM. */
  private static Properties baseProps(boolean cpu, boolean wall) {
    Properties props = new Properties();
    props.put(ProfilingConfig.PROFILING_DATADOG_PROFILER_CPU_ENABLED, Boolean.toString(cpu));
    props.put(ProfilingConfig.PROFILING_DATADOG_PROFILER_WALL_ENABLED, Boolean.toString(wall));
    props.put(ProfilingConfig.PROFILING_ALLOCATION_ENABLED, "false");
    props.put(ProfilingConfig.PROFILING_HEAP_ENABLED, "false");
    return props;
  }

  private static Properties withOptions(Properties props, String options) {
    props.put(ProfilingConfig.PROFILING_DATADOG_PROFILER_OPTIONS, options);
    return props;
  }

  /** A configuration given to the Datadog profiler: its settings and the provider of the others. */
  private static final class Config {
    final datadog.trace.api.profiling.ProfilingConfig profiling;
    final DatadogProfilerConfig ddprof;
    final ConfigProvider provider;

    Config(Properties props) {
      this.profiling = profiling(props);
      this.ddprof = ddprof(props);
      this.provider = ConfigProvider.withPropertiesOverride(props);
    }
  }

  private static Config config(Properties props) {
    return new Config(props);
  }

  private static RecordingSettings from(Config config) {
    return RecordingSettings.from(config.profiling, config.ddprof, config.provider);
  }

  private static RecordingSettings from(Config config, Map<ProfilingMode, Boolean> overrides) {
    return RecordingSettings.from(config.profiling, config.ddprof, config.provider, overrides);
  }

  private static RecordingSettings of(Config config, Map<ProfilingMode, Boolean> overrides) {
    return RecordingSettings.of(config.profiling, config.ddprof, config.provider, overrides);
  }

  private static boolean anyProfilingModeEnabled(
      Config config, Map<ProfilingMode, Boolean> overrides) {
    return DatadogProfiler.isAnyProfilingModeEnabled(
        config.profiling, config.ddprof, config.provider, overrides);
  }

  private static RecordingSettings settings(Properties props) {
    return from(config(props));
  }

  private static Config config(
      boolean cpu, boolean wall, String cpuIntervalMs, String wallIntervalMs) {
    Properties props = new Properties();
    props.put(ProfilingConfig.PROFILING_DATADOG_PROFILER_CPU_ENABLED, Boolean.toString(cpu));
    props.put(ProfilingConfig.PROFILING_DATADOG_PROFILER_WALL_ENABLED, Boolean.toString(wall));
    if (cpuIntervalMs != null) {
      props.put(ProfilingConfig.PROFILING_DATADOG_PROFILER_CPU_INTERVAL, cpuIntervalMs);
    }
    if (wallIntervalMs != null) {
      props.put(ProfilingConfig.PROFILING_DATADOG_PROFILER_WALL_INTERVAL, wallIntervalMs);
    }
    return config(props);
  }
}
