package com.datadog.profiling.ddprof;

import static com.datadog.profiling.controller.ProfilingSupport.isAllocationSamplerSafe;
import static com.datadog.profiling.controller.ProfilingSupport.isOldObjectSampleAvailable;
import static datadog.environment.JavaVirtualMachine.isJ9;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_DATADOG_PROFILER_STACKDEPTH;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_STACKDEPTH;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_STACKDEPTH_DEFAULT;
import static datadog.trace.api.config.TraceInstrumentationConfig.TRACE_ENABLED;

import com.datadog.profiling.controller.ProfilingSupport;
import datadog.environment.JavaVirtualMachine;
import datadog.trace.api.profiling.ProfilingConfig;
import datadog.trace.bootstrap.config.provider.ConfigProvider;
import java.lang.management.ManagementFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class DatadogProfilerConfig {
  private static final Logger log = LoggerFactory.getLogger(DatadogProfilerConfig.class);

  /**
   * @param profiling the profiler settings
   * @param configProvider the provider of the settings that are not in config groups yet
   * @return whether wall clock profiling is enabled unless the configuration disables it: it is
   *     disabled unless opted in on J9, in ultra minimal mode, and when tracing is disabled
   */
  public static boolean isWallClockProfilerEnabledByDefault(
      ProfilingConfig profiling, ConfigProvider configProvider) {
    return !(profiling.ultraMinimal() || !isTracingEnabled(configProvider) || isJ9());
  }

  // TODO(CFG-23) Read the tracing activation from a config group once tracing has one
  private static boolean isTracingEnabled(ConfigProvider configProvider) {
    return configProvider.getBoolean(TRACE_ENABLED, true);
  }

  static boolean isJmethodIDSafe() {
    return ProfilingSupport.isJmethodIDSafe();
  }

  static boolean isMemoryLeakProfilingSafe() {
    return ProfilingSupport.isLiveHeapProfilingSafe();
  }

  /**
   * @param profiling the profiler settings
   * @return the value of the allocation profiling setting, whether the Datadog profiler can do it
   *     or not, see {@link #isAllocationProfilingEnabled(ProfilingConfig)}
   */
  public static boolean getAllocationProfilingSetting(ProfilingConfig profiling) {
    return profiling.allocationEnabled(isJmethodIDSafe());
  }

  public static boolean isAllocationProfilingEnabled(ProfilingConfig profiling) {
    // JVMTI Allocation Sampler is available since Java 11
    if (JavaVirtualMachine.isJavaVersionAtLeast(11)) {
      boolean dflt = isJmethodIDSafe();
      boolean enableDdprofAlloc = getAllocationProfilingSetting(profiling);

      if (!dflt && enableDdprofAlloc) {
        log.warn(
            "Allocation profiling was enabled although it is not considered stable on this JVM version.");
      }
      return enableDdprofAlloc;
    }
    return false;
  }

  /**
   * @param profiling the profiler settings
   * @return the value of the live heap profiling setting, whichever profiler does it, see {@link
   *     #isMemoryLeakProfilingEnabled(ProfilingConfig,
   *     datadog.trace.api.profiling.DatadogProfilerConfig)} for the Datadog profiler
   */
  public static boolean getHeapProfilingSetting(ProfilingConfig profiling) {
    return profiling.heapEnabled(isMemoryLeakProfilingSafe());
  }

  // TODO(CFG-5) Read the stack depth from ProfilingConfig once the registry declares
  // DD_PROFILING_STACKDEPTH as an int rather than a boolean
  public static int getStackDepth(ConfigProvider configProvider) {
    return configProvider.getInteger(
        PROFILING_STACKDEPTH, PROFILING_STACKDEPTH_DEFAULT, PROFILING_DATADOG_PROFILER_STACKDEPTH);
  }

  public static boolean isCpuProfilerEnabled(
      datadog.trace.api.profiling.DatadogProfilerConfig ddprof) {
    return ddprof.cpuEnabled();
  }

  public static String getProfilerOptions(
      datadog.trace.api.profiling.DatadogProfilerConfig ddprof) {
    return ddprof.profilerOptions();
  }

  public static int getCpuInterval(datadog.trace.api.profiling.DatadogProfilerConfig ddprof) {
    return ddprof.cpuInterval();
  }

  public static String getSchedulingEvent(
      datadog.trace.api.profiling.DatadogProfilerConfig ddprof) {
    return ddprof.schedulingEvent();
  }

  public static int getSchedulingEventInterval(
      datadog.trace.api.profiling.DatadogProfilerConfig ddprof) {
    return ddprof.schedulingEventInterval();
  }

  public static boolean isWallClockProfilerEnabled(
      ProfilingConfig profiling,
      datadog.trace.api.profiling.DatadogProfilerConfig ddprof,
      ConfigProvider configProvider) {
    return ddprof.wallEnabled(isWallClockProfilerEnabledByDefault(profiling, configProvider));
  }

  public static int getWallInterval(datadog.trace.api.profiling.DatadogProfilerConfig ddprof) {
    return ddprof.wallInterval();
  }

  public static boolean getWallCollapsing(
      datadog.trace.api.profiling.DatadogProfilerConfig ddprof) {
    return ddprof.wallCollapsing();
  }

  /**
   * Checks whether the wall-clock context filter should be used.<br>
   * The context filter will make wall-clock profiler to pick candidate threads only from threads
   * with attached tracing context.<br>
   * If context filter is not used (this method returns {@literal false}) all threads will be
   * considered for wallclock sampling.
   *
   * @param ddprof the Datadog profiler settings
   * @param configProvider the associated config provider
   * @return {@literal true} if the wallclock sampler should use context filtering, {@literal false}
   *     otherwise
   */
  public static boolean getWallContextFilter(
      datadog.trace.api.profiling.DatadogProfilerConfig ddprof, ConfigProvider configProvider) {
    // Context filtering requires tracing to be enabled - without tracing,
    // there are no span contexts to filter on, so threads would never be added
    // to the filter, resulting in no walltime samples.
    if (!isTracingEnabled(configProvider)) {
      return false;
    }
    return ddprof.wallContextFilter();
  }

  public static int getAllocationInterval(
      datadog.trace.api.profiling.DatadogProfilerConfig ddprof) {
    return ddprof.allocationInterval();
  }

  public static boolean isMemoryLeakProfilingEnabled(
      ProfilingConfig profiling, datadog.trace.api.profiling.DatadogProfilerConfig ddprof) {
    boolean unifiedEnabled = getHeapProfilingSetting(profiling);
    if (!unifiedEnabled) {
      return false;
    }
    // isJmethodIDSafe() alone is not sufficient — Java 8 is jmethodID-safe but lacks the sampler.
    boolean isSafe = isAllocationSamplerSafe();
    boolean enableDdprofMemleak = ddprof.liveHeapEnabled(isSafe);
    if (!isSafe && enableDdprofMemleak) {
      log.warn(
          "Live heap profiling (ddprof) was enabled although it is not considered stable"
              + " on this JVM version.");
    }
    if (!enableDdprofMemleak && !isOldObjectSampleAvailable()) {
      log.warn(
          "ddprof live heap profiling is disabled and JFR OldObjectSample is not available"
              + " on this JVM. Live heap profiling will be inactive.");
    }
    return enableDdprofMemleak;
  }

  public static boolean isLiveHeapSizeTrackingEnabled(
      datadog.trace.api.profiling.DatadogProfilerConfig ddprof) {
    return ddprof.liveHeapTrackSizeEnabled();
  }

  public static int getLiveHeapSamplePercent(
      datadog.trace.api.profiling.DatadogProfilerConfig ddprof) {
    return ddprof.liveHeapSamplePercent();
  }

  public static long getMemleakInterval(datadog.trace.api.profiling.DatadogProfilerConfig ddprof) {
    long maxheap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getMax();
    long memleakIntervalDefault =
        maxheap <= 0 ? 1024 * 1024 : maxheap / Math.max(1, ddprof.liveHeapCapacity());
    return ddprof.liveHeapInterval(memleakIntervalDefault);
  }

  public static int getMemleakCapacity(datadog.trace.api.profiling.DatadogProfilerConfig ddprof) {
    return ddprof.liveHeapCapacity();
  }

  public static boolean isNativeMemoryProfilingEnabled(
      datadog.trace.api.profiling.DatadogProfilerConfig ddprof) {
    return ddprof.nativeMemoryEnabled();
  }

  public static int getNativeMemoryInterval(
      datadog.trace.api.profiling.DatadogProfilerConfig ddprof) {
    return ddprof.nativeMemoryInterval();
  }

  public static boolean isNativeSocketProfilingEnabled(
      datadog.trace.api.profiling.DatadogProfilerConfig ddprof) {
    return ddprof.nativeSocketEnabled();
  }

  public static String getNativeSocketInterval(
      datadog.trace.api.profiling.DatadogProfilerConfig ddprof) {
    return ddprof.nativeSocketInterval();
  }

  public static int getSafeMode(datadog.trace.api.profiling.DatadogProfilerConfig ddprof) {
    return ddprof.safeMode();
  }

  public static String getCStack(datadog.trace.api.profiling.DatadogProfilerConfig ddprof) {
    String cstack = ddprof.cstack();
    if (cstack.startsWith("vm") && !(JavaVirtualMachine.isHotspot())) {
      // can't use the VM stackwalking on non-hotspot VMs
      // fall-back to 'dwarf' unwinding
      cstack = "dwarf";
    }
    return cstack;
  }

  public static boolean omitLineNumbers(datadog.trace.api.profiling.DatadogProfilerConfig ddprof) {
    return !ddprof.lineNumbers();
  }

  public static String getLogLevel(datadog.trace.api.profiling.DatadogProfilerConfig ddprof) {
    return ddprof.logLevel();
  }

  public static boolean enableJMethodIDOptim(
      datadog.trace.api.profiling.DatadogProfilerConfig ddprof) {
    return ddprof.jmethodIdOptimEnabled();
  }
}
