package com.datadog.profiling.ddprof;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.datadoghq.profiler.LogicalTaskBridge;
import datadog.libs.ddprof.DdprofLibraryLoader;
import datadog.trace.api.Config;
import datadog.trace.api.config.ProfilingConfig;
import datadog.trace.bootstrap.config.provider.ConfigProvider;
import datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink;
import java.nio.file.Paths;
import java.util.Properties;
import java.util.function.Consumer;
import java.util.function.IntPredicate;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;

class DatadogProfilerCpaTest {
  @BeforeEach
  void requireProfiler() {
    Throwable reason;
    try {
      reason = DdprofLibraryLoader.javaProfiler().getReasonNotLoaded();
    } catch (Throwable t) {
      reason = t;
    }
    Assumptions.assumeTrue(reason == null, "Profiler not available: " + reason);
  }

  @Test
  void cpaOptionIsPassedOnlyWhenEnabled() throws Exception {
    assertTrue(startCmd(profiler(true)).contains(",cpa=true"));
    assertFalse(startCmd(profiler(false)).contains("cpa="));
  }

  @Test
  void sinkIsNoOpWhenCpaIsDisabled() {
    assertSame(LogicalTaskSink.NOOP, profiler(false).logicalTaskSink());
  }

  @Test
  void sinkIsNoOpWhenTheLoadedDdprofLacksTheHooks() {
    // the pinned ddprof release predates the CPA hooks; a CPA build makes this sink real
    Assumptions.assumeFalse(
        new LogicalTaskBridge(null, reason -> {}).isSupported(),
        "the loaded ddprof ships the CPA hooks");
    assertSame(LogicalTaskSink.NOOP, profiler(true).logicalTaskSink());
  }

  @Test
  void tracedWaitsInstallTheTracersAdmissionOfNativeWaits() {
    Properties props = tracedWaitsProperties();
    props.put(ProfilingConfig.PROFILING_CPA_ENABLED, "true");

    withProfilerBridge(
        props,
        bridge -> {
          ArgumentCaptor<IntPredicate> admission = ArgumentCaptor.forClass(IntPredicate.class);
          verify(bridge).setCpaWaitAdmission(admission.capture());
          // the tracer admits a wait only for the sampled task the thread runs, and none runs here
          assertFalse(admission.getValue().test(0));
          assertFalse(admission.getValue().test(7));
        });
  }

  @Test
  void noNativeWaitAdmissionWhileCpaIsDisabled() {
    Properties props = tracedWaitsProperties();
    props.put(ProfilingConfig.PROFILING_CPA_ENABLED, "false");

    withProfilerBridge(props, bridge -> verify(bridge, never()).setCpaWaitAdmission(any()));
  }

  @Test
  void noNativeWaitAdmissionWhileTheParkEdgesHookOwnsTheWakeUps() {
    Properties props = tracedWaitsProperties();
    props.put(ProfilingConfig.PROFILING_CPA_ENABLED, "true");
    props.put(ProfilingConfig.PROFILING_CPA_PARK_EDGES, "true");

    withProfilerBridge(props, bridge -> verify(bridge, never()).setCpaWaitAdmission(any()));
  }

  private static Properties tracedWaitsProperties() {
    Properties props = new Properties();
    props.put(ProfilingConfig.PROFILING_ENABLED, "true");
    props.put(ProfilingConfig.PROFILING_DATADOG_PROFILER_ENABLED, "true");
    return props;
  }

  /** Builds a profiler over {@code props} and checks the bridge it made, which is a mock. */
  private static void withProfilerBridge(Properties props, Consumer<LogicalTaskBridge> check) {
    Config config = Config.get(props);
    try (MockedStatic<Config> configs = mockStatic(Config.class, CALLS_REAL_METHODS);
        MockedConstruction<LogicalTaskBridge> bridges = mockConstruction(LogicalTaskBridge.class)) {
      configs.when(() -> Config.get()).thenReturn(config);
      DatadogProfiler.newInstance(ConfigProvider.withPropertiesOverride(props));
      assertEquals(1, bridges.constructed().size());
      check.accept(bridges.constructed().get(0));
    }
  }

  private static DatadogProfiler profiler(boolean cpa) {
    Properties props = new Properties();
    props.put(ProfilingConfig.PROFILING_CPA_ENABLED, Boolean.toString(cpa));
    return DatadogProfiler.newInstance(ConfigProvider.withPropertiesOverride(props));
  }

  private static String startCmd(DatadogProfiler profiler) {
    return profiler.cmdStartProfiling(Paths.get("/tmp/target.jfr"));
  }
}
