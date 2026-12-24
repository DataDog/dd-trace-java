package com.datadog.profiling.ddprof;

import static java.util.Collections.emptyMap;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

import com.datadog.profiling.controller.OngoingRecording;
import com.datadog.profiling.utils.ProfilingMode;
import datadog.environment.OperatingSystem;
import datadog.libs.ddprof.DdprofLibraryLoader;
import datadog.trace.api.config.ProfilingConfig;
import datadog.trace.api.config.TraceInstrumentationConfig;
import datadog.trace.api.profiling.ProfilingScope;
import datadog.trace.api.profiling.RecordingData;
import datadog.trace.bootstrap.config.provider.ConfigProvider;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Properties;
import java.util.UUID;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.openjdk.jmc.common.item.IItemCollection;
import org.openjdk.jmc.flightrecorder.JfrLoaderToolkit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

class DatadogProfilerTest {
  private static final Logger log = LoggerFactory.getLogger(DatadogProfilerTest.class);

  @BeforeEach
  public void setup() {
    Assumptions.assumeTrue(OperatingSystem.isLinux());
  }

  @Test
  void test() throws Exception {
    assertDoesNotThrow(
        () -> DdprofLibraryLoader.jvmAccess().getReasonNotLoaded(), "Profiler not available");
    DatadogProfiler profiler = DatadogProfiler.newInstance(ConfigProvider.getInstance());
    assertFalse(profiler.enabledModes().isEmpty());

    if (profiler.isActive()) {
      // apparently the CI is already running with Datadog profiler attached (?)
      log.warn("Datadog profiler is already running. Skipping the test.");
      return;
    }

    assertFalse(DatadogProfiler.isRecordingActive());
    OngoingRecording recording = profiler.start();
    if (recording != null) {
      try {
        assertTrue(DatadogProfiler.isRecordingActive());
        long cumulative = 0L;
        for (int i = 0; i < 5000; i++) {
          cumulative ^= UUID.randomUUID().getLeastSignificantBits();
        }
        log.info("calculated: {}", cumulative);
        RecordingData data = profiler.stop(recording);
        assertFalse(DatadogProfiler.isRecordingActive());
        assertNotNull(data);
        IItemCollection events = JfrLoaderToolkit.loadEvents(data.getStream());
        assertTrue(events.hasItems());
      } finally {
        recording.stop();
      }
    } else {
      log.warn("Datadog Profiler is not available. Skipping test.");
    }
  }

  @ParameterizedTest
  @MethodSource("profilingModes")
  void testStartCmd(boolean cpu, boolean wall, boolean alloc, boolean memleak) throws Exception {
    assertDoesNotThrow(
        () -> DdprofLibraryLoader.jvmAccess().getReasonNotLoaded(), "Profiler not available");
    DatadogProfiler profiler =
        DatadogProfiler.newInstance(configProvider(cpu, wall, alloc, memleak));

    Path targetFile = Paths.get("/tmp/target.jfr");
    String cmd = profiler.cmdStartProfiling(targetFile);

    if (profiler.enabledModes().contains(ProfilingMode.CPU)) {
      assertTrue(cmd.contains("cpu="), cmd);
    }
    if (profiler.enabledModes().contains(ProfilingMode.WALL)) {
      assertTrue(cmd.contains("wall="), cmd);
    }
    if (profiler.enabledModes().contains(ProfilingMode.ALLOCATION)) {
      assertTrue(cmd.matches(".*?memory=[0-9]+b?:.*?a.*"), cmd);
    }
    if (profiler.enabledModes().contains(ProfilingMode.MEMLEAK)) {
      assertTrue(cmd.matches(".*?memory=[0-9]+b?:.*?[lL].*"), cmd);
    }
  }

  private static Stream<Arguments> profilingModes() {
    return IntStream.range(0, 1 << 4)
        .mapToObj(x ->
            Arguments.of((x & 0x1000) != 0, (x & 0x100) != 0, (x & 0x10) != 0, (x & 0x1) != 0));
  }

  @ParameterizedTest
  @MethodSource("jmethodIDOptimSettings")
  void testStartCmdJMethodIDOptim(String ddprofValue, String asyncValue, String expectedOption)
      throws Exception {
    assertDoesNotThrow(
        () -> DdprofLibraryLoader.jvmAccess().getReasonNotLoaded(), "Profiler not available");

    Properties props = new Properties();
    if (ddprofValue != null) {
      props.put(ProfilingConfig.PROFILING_DATADOG_PROFILER_JMETHODID_OPTIM_ENABLED, ddprofValue);
    }
    if (asyncValue != null) {
      props.put(JMETHODID_OPTIM_ASYNC_KEY, asyncValue);
    }
    DatadogProfiler profiler =
        DatadogProfiler.newInstance(ConfigProvider.withPropertiesOverride(props));

    String cmd = startCmd(profiler);
    if (expectedOption == null) {
      assertFalse(cmd.contains("fjmethodid"), cmd);
    } else {
      assertTrue(Arrays.asList(cmd.split(",")).contains(expectedOption), cmd);
      assertEquals(cmd.indexOf("fjmethodid"), cmd.lastIndexOf("fjmethodid"), cmd);
    }
  }

  private static final String JMETHODID_OPTIM_ASYNC_KEY =
      "profiling.experimental.async.jmethodid_optim.enabled";

  private static Stream<Arguments> jmethodIDOptimSettings() {
    return Stream.of(
        // unset leaves the jmethodID mode to ddprof
        Arguments.of(null, null, null),
        Arguments.of("", null, null),
        Arguments.of("true", null, "fjmethodid=false"),
        Arguments.of("false", null, "fjmethodid=true"),
        // an invalid boolean reads as false, as for every boolean setting
        Arguments.of("yes", null, "fjmethodid=true"),
        // the async alias applies only when the ddprof key is unset
        Arguments.of(null, "true", "fjmethodid=false"),
        Arguments.of(null, "false", "fjmethodid=true"),
        Arguments.of("false", "true", "fjmethodid=true"),
        Arguments.of("true", "false", "fjmethodid=false"));
  }

  @Test
  void testStartCmdExperimentalOptionsExtendAndOverrideDerivedOptions() throws Exception {
    assertDoesNotThrow(
        () -> DdprofLibraryLoader.jvmAccess().getReasonNotLoaded(), "Profiler not available");

    Properties props = new Properties();
    props.put(ProfilingConfig.PROFILING_DATADOG_PROFILER_OPTIONS, "cpu=7m,nativemem=131072");
    // wall clock is disabled by default on J9, so opt in explicitly to keep the derived-option
    // assertions JVM-independent
    props.put(ProfilingConfig.PROFILING_DATADOG_PROFILER_WALL_ENABLED, "true");
    props.put(ProfilingConfig.PROFILING_DATADOG_PROFILER_LOG_LEVEL, "DEBUG");
    DatadogProfiler profiler =
        DatadogProfiler.newInstance(ConfigProvider.withPropertiesOverride(props));

    Path targetFile = Paths.get("/tmp/target.jfr");
    String cmd = profiler.cmdStartProfiling(targetFile);
    assertTrue(cmd.startsWith("start,jfr,file=" + targetFile.toAbsolutePath()));
    int explicitCpuOption = cmd.lastIndexOf(",cpu=7m");
    assertTrue(explicitCpuOption >= 0);
    assertEquals(explicitCpuOption, cmd.indexOf(",cpu="));
    assertTrue(cmd.contains(",wall="));
    assertTrue(cmd.contains(",loglevel=DEBUG"));
    assertTrue(cmd.endsWith(",cpu=7m,nativemem=131072"));
    assertTrue(profiler.enabledModes().contains(ProfilingMode.NATIVEMEM));
  }

  @Test
  void testExperimentalEventOptionOverridesDerivedCpuOption() throws Exception {
    assertDoesNotThrow(
        () -> DdprofLibraryLoader.jvmAccess().getReasonNotLoaded(), "Profiler not available");

    Properties props = new Properties();
    props.put(ProfilingConfig.PROFILING_DATADOG_PROFILER_OPTIONS, "event=cycles");
    DatadogProfiler profiler =
        DatadogProfiler.newInstance(ConfigProvider.withPropertiesOverride(props));

    String cmd = startCmd(profiler);
    assertFalse(cmd.contains(",cpu="), cmd);
    assertTrue(cmd.endsWith(",event=cycles"), cmd);
    assertTrue(profiler.enabledModes().contains(ProfilingMode.CPU));
  }

  @Test
  void testExperimentalNoopEventDisablesCpuMode() throws Exception {
    assertDoesNotThrow(
        () -> DdprofLibraryLoader.jvmAccess().getReasonNotLoaded(), "Profiler not available");

    Properties props = new Properties();
    props.put(ProfilingConfig.PROFILING_DATADOG_PROFILER_SCHEDULING_EVENT, "cycles");
    props.put(ProfilingConfig.PROFILING_DATADOG_PROFILER_OPTIONS, "event=noop");
    DatadogProfiler profiler =
        DatadogProfiler.newInstance(ConfigProvider.withPropertiesOverride(props));

    String cmd = startCmd(profiler);
    assertFalse(cmd.contains(",event=cycles"), cmd);
    assertTrue(cmd.endsWith(",event=noop"), cmd);
    assertFalse(profiler.enabledModes().contains(ProfilingMode.CPU));
  }

  @Test
  void testExperimentalMemoryOptionUpdatesEnabledModes() throws Exception {
    assertDoesNotThrow(
        () -> DdprofLibraryLoader.jvmAccess().getReasonNotLoaded(), "Profiler not available");

    Properties props = new Properties();
    props.put(ProfilingConfig.PROFILING_ALLOCATION_ENABLED, "false");
    props.put(ProfilingConfig.PROFILING_HEAP_ENABLED, "false");
    props.put(ProfilingConfig.PROFILING_DATADOG_PROFILER_OPTIONS, "memory=262144b:a");
    DatadogProfiler profiler =
        DatadogProfiler.newInstance(ConfigProvider.withPropertiesOverride(props));

    assertTrue(profiler.enabledModes().contains(ProfilingMode.ALLOCATION));
    assertFalse(profiler.enabledModes().contains(ProfilingMode.MEMLEAK));
    String cmd = startCmd(profiler);
    assertTrue(cmd.endsWith(",memory=262144b:a"), cmd);
    assertEquals(cmd.indexOf(",memory="), cmd.lastIndexOf(",memory="), cmd);

    props.put(ProfilingConfig.PROFILING_ALLOCATION_ENABLED, "true");
    props.put(ProfilingConfig.PROFILING_DATADOG_PROFILER_OPTIONS, "memory=262144b:l:0.1");
    profiler = DatadogProfiler.newInstance(ConfigProvider.withPropertiesOverride(props));

    assertFalse(profiler.enabledModes().contains(ProfilingMode.ALLOCATION));
    assertTrue(profiler.enabledModes().contains(ProfilingMode.MEMLEAK));
    cmd = startCmd(profiler);
    assertTrue(cmd.endsWith(",memory=262144b:l:0.1"), cmd);
    assertEquals(cmd.indexOf(",memory="), cmd.lastIndexOf(",memory="), cmd);
  }

  @Test
  void testStartCmdNativeMemDisabledByDefault() throws Exception {
    assertDoesNotThrow(
        () -> DdprofLibraryLoader.jvmAccess().getReasonNotLoaded(), "Profiler not available");

    DatadogProfiler profiler = DatadogProfiler.newInstance(ConfigProvider.getInstance());
    assertFalse(profiler.enabledModes().contains(ProfilingMode.NATIVEMEM));

    assertFalse(startCmd(profiler).contains(",nativemem="));
  }

  @Test
  void testStartCmdNativeMemEnabled() throws Exception {
    assertDoesNotThrow(
        () -> DdprofLibraryLoader.jvmAccess().getReasonNotLoaded(), "Profiler not available");

    Properties props = new Properties();
    props.put(ProfilingConfig.PROFILING_DATADOG_PROFILER_NATIVEMEM_ENABLED, "true");
    props.put(ProfilingConfig.PROFILING_DATADOG_PROFILER_NATIVEMEM_INTERVAL, "131072");
    DatadogProfiler profiler =
        DatadogProfiler.newInstance(ConfigProvider.withPropertiesOverride(props));
    assertTrue(profiler.enabledModes().contains(ProfilingMode.NATIVEMEM));

    assertTrue(startCmd(profiler).contains(",nativemem=131072"));
  }

  @Test
  void testStartCmdNativeSocketDisabledByDefault() throws Exception {
    assertDoesNotThrow(
        () -> DdprofLibraryLoader.jvmAccess().getReasonNotLoaded(), "Profiler not available");

    DatadogProfiler profiler = DatadogProfiler.newInstance(ConfigProvider.getInstance());
    assertFalse(profiler.enabledModes().contains(ProfilingMode.NATIVESOCKET));

    assertFalse(startCmd(profiler).contains(",natsock"));
  }

  @Test
  void testStartCmdNativeSocketEnabledWithoutInterval() throws Exception {
    assertDoesNotThrow(
        () -> DdprofLibraryLoader.jvmAccess().getReasonNotLoaded(), "Profiler not available");

    Properties props = new Properties();
    props.put(ProfilingConfig.PROFILING_DATADOG_PROFILER_NATIVESOCKET_ENABLED, "true");
    DatadogProfiler profiler =
        DatadogProfiler.newInstance(ConfigProvider.withPropertiesOverride(props));
    assertTrue(profiler.enabledModes().contains(ProfilingMode.NATIVESOCKET));

    String cmd = startCmd(profiler);
    assertTrue(cmd.contains(",natsock"));
    assertFalse(cmd.contains(",natsock="));
  }

  @Test
  void testStartCmdNativeSocketEnabledWithInterval() throws Exception {
    assertDoesNotThrow(
        () -> DdprofLibraryLoader.jvmAccess().getReasonNotLoaded(), "Profiler not available");

    Properties props = new Properties();
    props.put(ProfilingConfig.PROFILING_DATADOG_PROFILER_NATIVESOCKET_ENABLED, "true");
    props.put(ProfilingConfig.PROFILING_DATADOG_PROFILER_NATIVESOCKET_INTERVAL, "100us");
    DatadogProfiler profiler =
        DatadogProfiler.newInstance(ConfigProvider.withPropertiesOverride(props));
    assertTrue(profiler.enabledModes().contains(ProfilingMode.NATIVESOCKET));

    assertTrue(startCmd(profiler).contains(",natsock=100us"));
  }

  private static String startCmd(DatadogProfiler profiler) throws Exception {
    Path targetFile = Files.createTempFile(Paths.get("/tmp"), "target_", ".jfr");
    return profiler.cmdStartProfiling(targetFile);
  }

  @ParameterizedTest
  @MethodSource("wallContextFilterModes")
  void testWallContextFilter(boolean tracingEnabled, boolean contextFilterEnabled)
      throws Exception {
    // Skip test if profiler native library is not available (e.g., on macOS)
    try {
      Throwable reason = DdprofLibraryLoader.jvmAccess().getReasonNotLoaded();
      if (reason != null) {
        Assumptions.assumeTrue(false, "Profiler not available: " + reason.getMessage());
      }
    } catch (Throwable e) {
      Assumptions.assumeTrue(false, "Profiler not available: " + e.getMessage());
    }

    Properties props = new Properties();
    props.put(ProfilingConfig.PROFILING_DATADOG_PROFILER_WALL_ENABLED, "true");
    props.put(TraceInstrumentationConfig.TRACE_ENABLED, Boolean.toString(tracingEnabled));
    props.put(
        ProfilingConfig.PROFILING_DATADOG_PROFILER_WALL_CONTEXT_FILTER,
        Boolean.toString(contextFilterEnabled));

    DatadogProfiler profiler =
        DatadogProfiler.newInstance(ConfigProvider.withPropertiesOverride(props));

    Path targetFile = Paths.get("/tmp/target.jfr");
    String cmd = profiler.cmdStartProfiling(targetFile);

    assertTrue(cmd.contains("wall="), "Command should contain wall profiling: " + cmd);

    if (tracingEnabled && contextFilterEnabled) {
      assertTrue(
          cmd.contains(",filter=0"),
          "Command should contain ',filter=0' when tracing and context filter are enabled: " + cmd);
    } else {
      assertTrue(
          cmd.contains(",filter="),
          "Command should contain ',filter=' when tracing is disabled or context filter is disabled: "
              + cmd);
      if (cmd.contains(",filter=0")) {
        throw new AssertionError(
            "Command should not contain ',filter=0' when tracing is disabled or context filter is disabled: "
                + cmd);
      }
    }
  }

  private static Stream<Arguments> wallContextFilterModes() {
    return Stream.of(
        Arguments.of(true, true), // tracing enabled, context filter enabled -> filter=0
        Arguments.of(true, false), // tracing enabled, context filter disabled -> filter=
        Arguments.of(
            false, true), // tracing disabled, context filter enabled -> filter= (tracing disabled
        // overrides)
        Arguments.of(false, false) // tracing disabled, context filter disabled -> filter=
        );
  }

  @Test
  public void testContextRegistration() {
    // warning - the profiler is a process wide singleton and can't be reinitialised
    // so there is only one shot to test it here, 'foo,bar' need to be kept in the same
    // order whether in the list or the enum, and any other test which tries to register
    // context attributes will fail
    Properties props = new Properties();
    props.put(ProfilingConfig.PROFILING_DATADOG_PROFILER_CPU_ENABLED, "true");
    props.put(ProfilingConfig.PROFILING_DATADOG_PROFILER_WALL_ENABLED, "true");
    props.put(ProfilingConfig.PROFILING_DATADOG_PROFILER_ALLOC_ENABLED, "true");
    props.put(ProfilingConfig.PROFILING_DATADOG_PROFILER_LIVEHEAP_ENABLED, "true");
    props.put(ProfilingConfig.PROFILING_CONTEXT_ATTRIBUTES, "foo,bar");
    DatadogProfiler profiler =
        DatadogProfiler.newInstance(ConfigProvider.withPropertiesOverride(props));
    assertTrue(profiler.setContextValue("foo", "abc"));
    assertTrue(profiler.setContextValue("bar", "abc"));
    assertTrue(profiler.setContextValue("foo", "xyz"));
    assertFalse(profiler.setContextValue("xyz", "foo"));

    DatadogProfilerContextSetter fooSetter = new DatadogProfilerContextSetter("foo", profiler);
    DatadogProfilerContextSetter barSetter = new DatadogProfilerContextSetter("bar", profiler);
    try (ProfilingScope ignored = new DatadogProfilingScope(profiler)) {
      fooSetter.set("foo0");
      barSetter.set("bar0");
      int[] snapshot1 = profiler.snapshot();
      try (ProfilingScope inner = new DatadogProfilingScope(profiler)) {
        fooSetter.set("foo1");
        barSetter.set("bar1");
        assertFalse(Arrays.equals(snapshot1, profiler.snapshot()));
        int[] snapshot2 = profiler.snapshot();
        inner.setContextValue("foo", "foo2");
        inner.setContextValue("bar", "bar2");
        assertFalse(Arrays.equals(snapshot2, profiler.snapshot()));
      }
    }

    // setSpanContext wipes all custom slots and automatically calls reapplyAppContext() to restore
    // them.
    int fooOffset = profiler.offsetOf("foo");
    fooSetter.set("reapply-me");
    assertNotEquals(0, profiler.snapshot()[fooOffset]);

    profiler.setSpanContext(1L, 1L, 0L, 1L);
    assertNotEquals(0, profiler.snapshot()[fooOffset]);

    profiler.reapplyAppContext();
    assertNotEquals(0, profiler.snapshot()[fooOffset]);

    // Scenario A: clearContextValue must clear the snapshot so reapply has nothing to restore
    profiler.clearContextValue("foo");
    assertEquals(0, profiler.snapshot()[fooOffset], "clearContextValue must clear ddprof slot");
    profiler.reapplyAppContext();
    assertEquals(
        0,
        profiler.snapshot()[fooOffset],
        "after clearContextValue, reapplyAppContext must not restore foo");

    // Scenario B: scope opened when snapshot is null — close() restores null (pre-scope state)
    {
      DatadogProfilingScope scope = new DatadogProfilingScope(profiler);
      scope.setContextValue("foo", "scope-val");
      assertNotEquals(0, profiler.snapshot()[fooOffset], "foo must be live inside scope");
      scope.close();
    }
    profiler.setSpanContext(1L, 1L, 0L, 1L);
    profiler.reapplyAppContext();
    assertEquals(
        0,
        profiler.snapshot()[fooOffset],
        "scope.close() restores pre-scope snapshot (null here), so reapply has nothing to restore");

    // Scenario B2: scope.close() immediately clears native slot — no span re-activation needed
    {
      DatadogProfilingScope scope = new DatadogProfilingScope(profiler);
      scope.setContextValue("foo", "immediate-clear-val");
      assertNotEquals(0, profiler.snapshot()[fooOffset], "foo must be live inside scope");
      scope.close();
      assertEquals(
          0,
          profiler.snapshot()[fooOffset],
          "scope.close() must immediately clear native slot without waiting for reapplyAppContext");
    }

    // Scenario B3: scope.close() immediately restores prior context to native slot
    fooSetter.set("outer-val");
    int outerEncoding = profiler.snapshot()[fooOffset];
    assertNotEquals(0, outerEncoding, "outer foo must be live before inner scope");
    {
      DatadogProfilingScope scope = new DatadogProfilingScope(profiler);
      scope.setContextValue("foo", "inner-val");
      int innerEncoding = profiler.snapshot()[fooOffset];
      assertNotEquals(outerEncoding, innerEncoding, "inner scope must change native slot");
      scope.close();
      assertEquals(
          outerEncoding,
          profiler.snapshot()[fooOffset],
          "scope.close() must immediately restore prior native slot value");
    }
    profiler.clearContextValue("foo");

    // Scenario C: reapplyAppContext is idempotent
    fooSetter.set("idempotent-value");
    profiler.setSpanContext(1L, 1L, 0L, 1L);
    profiler.reapplyAppContext();
    int afterFirst = profiler.snapshot()[fooOffset];
    assertNotEquals(0, afterFirst, "reapplyAppContext must restore foo");
    profiler.reapplyAppContext();
    assertEquals(
        afterFirst,
        profiler.snapshot()[fooOffset],
        "calling reapplyAppContext twice must produce the same result");

    // Scenario D: re-activation after child activation restores app attr
    int parentEncoding = profiler.snapshot()[fooOffset];
    assertNotEquals(0, parentEncoding, "foo must be set before child activation");
    profiler.setSpanContext(2L, 2L, 0L, 2L);
    assertEquals(
        parentEncoding,
        profiler.snapshot()[fooOffset],
        "setSpanContext auto-reapplies app context on child activation");
    profiler.setSpanContext(1L, 1L, 0L, 1L);
    profiler.reapplyAppContext();
    assertEquals(
        parentEncoding,
        profiler.snapshot()[fooOffset],
        "re-activation + reapply must restore parent app attr");

    // Scenario E: app attr set in child survives into next activation
    profiler.setSpanContext(2L, 2L, 0L, 2L);
    fooSetter.set("child-val");
    int childEncoding = profiler.snapshot()[fooOffset];
    assertNotEquals(0, childEncoding, "foo must be set in child context");
    profiler.setSpanContext(1L, 1L, 0L, 1L);
    assertEquals(
        childEncoding,
        profiler.snapshot()[fooOffset],
        "setSpanContext auto-reapplies app context (child-val) on re-activation");
    profiler.reapplyAppContext();
    assertEquals(
        childEncoding,
        profiler.snapshot()[fooOffset],
        "ThreadLocal ambient value must survive into the next activation");

    // Scenario F: app attributes are visible after the last span scope closes.
    // clearSpanContext() wipes all custom slots and automatically calls reapplyAppContext(),
    // restoring app attrs immediately.
    fooSetter.set("pre-close-val");
    assertNotEquals(0, profiler.snapshot()[fooOffset], "foo must be live before clearSpanContext");
    profiler.clearSpanContext();
    assertNotEquals(
        0, profiler.snapshot()[fooOffset], "clearSpanContext must auto-reapply app context");
    profiler.reapplyAppContext();
    assertNotEquals(
        0,
        profiler.snapshot()[fooOffset],
        "reapplyAppContext after clearSpanContext must restore foo");

    // Scenario G: no app value set — clearSpanContext + reapplyAppContext leaves slot empty
    profiler.clearContextValue("foo");
    profiler.clearAppContextSnapshot();
    profiler.clearSpanContext();
    profiler.reapplyAppContext();
    assertEquals(
        0,
        profiler.snapshot()[fooOffset],
        "reapplyAppContext with no snapshot must leave foo at 0");

    // Scenario H: scope.close() restores ambient context set before scope was opened
    fooSetter.set("ambient-val");
    // Activate a span so reapplyAppContext can write the value (validOffset=1 after
    // setSpanContext).
    profiler.setSpanContext(1L, 1L, 0L, 1L);
    profiler.reapplyAppContext();
    int ambientEncoding = profiler.snapshot()[fooOffset];
    assertNotEquals(0, ambientEncoding, "ambient foo must be live");
    {
      DatadogProfilingScope scope = new DatadogProfilingScope(profiler);
      scope.setContextValue("foo", "scope-override");
      assertNotEquals(
          ambientEncoding, profiler.snapshot()[fooOffset], "scope must override ambient");
      scope.close(); // must restore ambient snapshot, not nuke it
    }
    profiler.setSpanContext(1L, 1L, 0L, 1L);
    profiler.reapplyAppContext();
    assertEquals(
        ambientEncoding,
        profiler.snapshot()[fooOffset],
        "scope.close() must restore ambient context, not clear it");

    // Clean up after Scenario H so Acceptance tests start from a neutral state.
    profiler.clearContextValue("foo");
    profiler.clearSpanContext();

    // Acceptance 1: reapply happens automatically inside setSpanContext — no manual call needed.
    fooSetter.set("auto-reapply-val");
    assertNotEquals(0, profiler.snapshot()[fooOffset], "foo must be live before setSpanContext");
    profiler.setSpanContext(1L, 1L, 0L, 1L);
    // Deliberately NO profiler.reapplyAppContext() here.
    assertNotEquals(
        0,
        profiler.snapshot()[fooOffset],
        "Acceptance 1: setSpanContext must auto-restore app slot without explicit reapplyAppContext");
    profiler.clearContextValue("foo");

    // Acceptance 2: reapply happens automatically inside clearSpanContext — no manual call needed.
    fooSetter.set("clear-reapply-val");
    assertNotEquals(0, profiler.snapshot()[fooOffset], "foo must be live before clearSpanContext");
    profiler.clearSpanContext();
    // Deliberately NO profiler.reapplyAppContext() here.
    assertNotEquals(
        0,
        profiler.snapshot()[fooOffset],
        "Acceptance 2: clearSpanContext must auto-restore app slot without explicit reapplyAppContext");
    profiler.clearContextValue("foo");

    // Acceptance 3: no app value set — clearSpanContext leaves slot empty.
    profiler.clearContextValue("foo");
    profiler.clearAppContextSnapshot();
    profiler.clearSpanContext();
    // Deliberately NO profiler.reapplyAppContext() here.
    assertEquals(
        0,
        profiler.snapshot()[fooOffset],
        "Acceptance 3: clearSpanContext with no app value must leave foo at 0");

    // Acceptance 4: nonZeroCount accuracy — cleared snapshot is considered empty so a new
    // scope's save/restore does not leak a stale entry.
    fooSetter.set("v1");
    assertNotEquals(0, profiler.snapshot()[fooOffset], "foo must be live after set");
    profiler.clearContextValue("foo");
    assertEquals(0, profiler.snapshot()[fooOffset], "foo must be 0 after clearContextValue");
    {
      DatadogProfilingScope scope4 = new DatadogProfilingScope(profiler);
      scope4.setContextValue("foo", "v2");
      assertNotEquals(0, profiler.snapshot()[fooOffset], "foo must be live inside scope4");
      scope4.close();
    }
    assertEquals(
        0,
        profiler.snapshot()[fooOffset],
        "Acceptance 4: scope.close() must restore pre-scope empty state; nonZeroCount must not drift");

    // Acceptance 5: clearAppContextSnapshot() fully resets per-thread state so no stale value
    // leaks through.
    fooSetter.set("leak-check");
    assertNotEquals(0, profiler.snapshot()[fooOffset], "foo must be live before reset");
    profiler.clearContextValue("foo");
    profiler.clearAppContextSnapshot();
    {
      DatadogProfilingScope scope5 = new DatadogProfilingScope(profiler);
      scope5.setContextValue("foo", "after-reset");
      assertNotEquals(0, profiler.snapshot()[fooOffset], "foo must be live inside scope5");
      scope5.close();
    }
    profiler.setSpanContext(1L, 1L, 0L, 1L);
    // Deliberately NO profiler.reapplyAppContext() here — fold-in suffices.
    assertEquals(
        0,
        profiler.snapshot()[fooOffset],
        "Acceptance 5: after clearAppContextSnapshot, scope.close() restores empty state; no stale value leaks");

    // Acceptance 6: restoreAppContext does not throw when scope stack is absent on the restoring
    // thread. The guard is verified by the absence of an exception on the normal close path.
    profiler.clearSpanContext();
    profiler.clearContextValue("foo");
    profiler.clearAppContextSnapshot();
    assertDoesNotThrow(
        () -> {
          DatadogProfilingScope scope6 = new DatadogProfilingScope(profiler);
          scope6.setContextValue("foo", "guard-val");
          scope6.close();
        },
        "Acceptance 6: DatadogProfilingScope.close() must not throw even when scopeStack is absent");

    // Guard: a zero span id must not throw and must degrade to a clean clear that still reapplies
    // app context. The native setTraceContext rejects spanId==0 (IllegalArgumentException); the
    // bridge routes a zero span to clearTraceContext rather than letting that throw be swallowed
    // over stale context. Span ids are non-zero by construction, so this only exercises the
    // defensive path. Note: the clean-clear-vs-stale distinction lives in the trace/span and
    // operation/resource slots, which this fixture does not expose (operation/resource context
    // attributes are not configured here, and snapshot() reads only custom app-attribute
    // encodings); so this locks the observable contract — no throw, app context preserved.
    profiler.clearSpanContext();
    profiler.clearContextValue("foo");
    profiler.clearAppContextSnapshot();
    fooSetter.set("zero-span-guard");
    assertNotEquals(
        0, profiler.snapshot()[fooOffset], "foo must be live before the zero-span activation");
    assertDoesNotThrow(
        () -> profiler.setSpanContext(1L, 0L, 0L, 1L),
        "Guard: a zero span id must not throw (routed to clearTraceContext, not a swallowed IAE)");
    assertNotEquals(
        0,
        profiler.snapshot()[fooOffset],
        "Guard: zero-span activation must degrade to a clean clear that still reapplies app context");
    profiler.clearContextValue("foo");

    // Regression: a native setContextValue rejection (e.g. an oversized value, >255 UTF-8 bytes)
    // clears the native slot; the prior value must be resynced immediately instead of only
    // reappearing on the next span boundary (a flicker the pre-migration DBB path never had,
    // since it retained the prior value continuously).
    fooSetter.set("valid-before-reject");
    int validEncoding = profiler.snapshot()[fooOffset];
    assertNotEquals(0, validEncoding, "foo must be live before the rejected write");
    StringBuilder oversized = new StringBuilder();
    for (int i = 0; i < 300; i++) {
      oversized.append('x');
    }
    assertFalse(
        profiler.setContextValue("foo", oversized.toString()),
        "an oversized (>255 UTF-8 bytes) value must be rejected");
    assertEquals(
        validEncoding,
        profiler.snapshot()[fooOffset],
        "a rejected write must not blank the slot; the prior value must stay visible immediately");
    profiler.clearContextValue("foo");

    // Regression: setTraceContext's trailing reapplyAppContext must not clobber the span-derived
    // value it just wrote natively to operationOffset/resourceOffset, even when that offset is
    // also app-owned (e.g. profiling.context.attributes names _dd.trace.operation/resource while
    // span-name/resource-name context is enabled). Reuses the "foo" app-owned offset as a stand-in
    // operationOffset — the profiler is a process-wide singleton and its context attributes can't
    // be reconfigured to register the real _dd.trace.operation/resource offsets here.
    profiler.setContextValue(fooOffset, "span-derived-value");
    int spanDerivedEncoding = profiler.snapshot()[fooOffset];
    assertNotEquals(0, spanDerivedEncoding, "fixture sanity: span-derived value must be live");
    profiler.clearContextValue("foo");

    fooSetter.set("stale-app-value");
    int appEncoding = profiler.snapshot()[fooOffset];
    assertNotEquals(0, appEncoding, "foo app value must be recorded before the trace-context call");
    assertNotEquals(
        spanDerivedEncoding,
        appEncoding,
        "fixture sanity: span-derived and app values must have distinct encodings");

    profiler.setTraceContext(1L, 1L, 0L, 1L, fooOffset, "span-derived-value", -1, null);
    assertEquals(
        spanDerivedEncoding,
        profiler.snapshot()[fooOffset],
        "setTraceContext's trailing reapplyAppContext must skip operationOffset/resourceOffset so"
            + " it doesn't overwrite the span-derived value just written to an app-owned offset");
    profiler.clearSpanContext();
    profiler.clearContextValue("foo");
  }

  @Test
  void reconfigureChangesStartCommand() throws Exception {
    DatadogProfiler profiler =
        DatadogProfiler.newInstance(configProvider(true, false, false, false));
    Path targetFile = Paths.get("/tmp/target.jfr");
    String cpuCommand = profiler.cmdStartProfiling(targetFile);
    assertTrue(cpuCommand.contains(",cpu="), cpuCommand);
    assertFalse(cpuCommand.contains(",wall="), cpuCommand);

    profiler.reconfigure(configProvider(false, true, false, false), emptyMap());

    String wallCommand = profiler.cmdStartProfiling(targetFile);
    assertFalse(wallCommand.contains(",cpu="), wallCommand);
    assertTrue(wallCommand.contains(",wall="), wallCommand);
    assertTrue(profiler.enabledModes().contains(ProfilingMode.WALL));
    assertFalse(profiler.enabledModes().contains(ProfilingMode.CPU));
  }

  @Test
  void failedStartWhateverTheFailureAllowsALaterStart() throws Exception {
    DatadogProfiler profiler =
        spy(DatadogProfiler.newInstance(configProvider(true, false, false, false)));
    doThrow(new IllegalArgumentException("bad option")).when(profiler).executeProfilerCmd(any());

    assertThrows(IllegalArgumentException.class, profiler::newRecording);

    // the failed start doesn't keep the profiler from being reconfigured, or started again
    assertDoesNotThrow(
        () -> profiler.reconfigure(configProvider(false, true, false, false), emptyMap()));
    assertThrows(IllegalArgumentException.class, profiler::newRecording);
  }

  @Test
  void restartWithNewConfiguration() throws Exception {
    DatadogProfiler profiler =
        DatadogProfiler.newInstance(configProvider(true, false, false, false));
    if (profiler.isActive()) {
      log.warn("Datadog profiler is already running. Skipping the test.");
      return;
    }

    OngoingRecording first = profiler.start();
    assertNotNull(first);
    try {
      assertThrows(
          IllegalStateException.class,
          () -> profiler.reconfigure(configProvider(false, true, false, false), emptyMap()));
    } finally {
      first.stop().release();
      first.close();
    }

    profiler.reconfigure(configProvider(false, true, false, false), emptyMap());
    OngoingRecording second = profiler.start();
    assertNotNull(second);
    try {
      assertTrue(profiler.isActive());
      assertTrue(profiler.enabledModes().contains(ProfilingMode.WALL));
    } finally {
      second.stop().release();
      second.close();
    }
  }

  private static ConfigProvider configProvider(
      boolean cpu, boolean wall, boolean alloc, boolean memleak) {
    Properties props = new Properties();
    props.put(ProfilingConfig.PROFILING_DATADOG_PROFILER_CPU_ENABLED, Boolean.toString(cpu));
    props.put(ProfilingConfig.PROFILING_DATADOG_PROFILER_WALL_ENABLED, Boolean.toString(wall));
    props.put(ProfilingConfig.PROFILING_DATADOG_PROFILER_ALLOC_ENABLED, Boolean.toString(alloc));
    props.put(
        ProfilingConfig.PROFILING_DATADOG_PROFILER_LIVEHEAP_ENABLED, Boolean.toString(memleak));
    return ConfigProvider.withPropertiesOverride(props);
  }
}
