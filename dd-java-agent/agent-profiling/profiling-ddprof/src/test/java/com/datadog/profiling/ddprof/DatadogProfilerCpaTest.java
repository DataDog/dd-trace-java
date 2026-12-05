package com.datadog.profiling.ddprof;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.datadoghq.profiler.LogicalTaskBridge;
import datadog.libs.ddprof.DdprofLibraryLoader;
import datadog.trace.api.config.ProfilingConfig;
import datadog.trace.bootstrap.config.provider.ConfigProvider;
import datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink;
import java.nio.file.Paths;
import java.util.Properties;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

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

  private static DatadogProfiler profiler(boolean cpa) {
    Properties props = new Properties();
    props.put(ProfilingConfig.PROFILING_CPA_ENABLED, Boolean.toString(cpa));
    return DatadogProfiler.newInstance(ConfigProvider.withPropertiesOverride(props));
  }

  private static String startCmd(DatadogProfiler profiler) {
    return profiler.cmdStartProfiling(Paths.get("/tmp/target.jfr"));
  }
}
