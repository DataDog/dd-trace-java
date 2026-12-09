package com.datadog.profiling.ddprof;

import static com.datadog.profiling.controller.ProfilingSupport.isAllocationSamplerSafe;
import static com.datadog.profiling.controller.ProfilingSupport.isOldObjectSampleAvailable;
import static datadog.environment.JavaVirtualMachine.isJ9;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_ALLOCATION_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CONTEXT_ATTRIBUTES;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CONTEXT_ATTRIBUTES_RESOURCE_NAME_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CONTEXT_ATTRIBUTES_SPAN_NAME_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_DATADOG_PROFILER_ALLOC_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_DATADOG_PROFILER_STACKDEPTH;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_HEAP_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_HEAP_TRACK_GENERATIONS;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_HEAP_TRACK_GENERATIONS_DEFAULT;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_QUEUEING_TIME_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_QUEUEING_TIME_ENABLED_DEFAULT;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_STACKDEPTH;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_STACKDEPTH_DEFAULT;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_ULTRA_MINIMAL;
import static datadog.trace.api.config.TraceInstrumentationConfig.TRACE_ENABLED;

import com.datadog.profiling.controller.ProfilingSupport;
import datadog.environment.JavaVirtualMachine;
import datadog.trace.api.config.ProfilingConfig;
import datadog.trace.bootstrap.config.provider.ConfigProvider;
import java.lang.management.ManagementFactory;
import java.util.Collections;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class DatadogProfilerConfig {
  private static final Logger log = LoggerFactory.getLogger(DatadogProfilerConfig.class);

  /**
   * @return whether wall clock profiling is enabled unless the configuration disables it: it is
   *     disabled unless opted in on J9, in ultra minimal mode, and when tracing is disabled
   */
  public static boolean isWallClockProfilerEnabledByDefault(ConfigProvider configProvider) {
    boolean isUltraMinimal = getBoolean(configProvider, PROFILING_ULTRA_MINIMAL, false);
    boolean isTracingEnabled = configProvider.getBoolean(TRACE_ENABLED, true);
    return !(isUltraMinimal || !isTracingEnabled || isJ9());
  }

  static boolean isJmethodIDSafe() {
    return ProfilingSupport.isJmethodIDSafe();
  }

  static boolean isMemoryLeakProfilingSafe() {
    return ProfilingSupport.isLiveHeapProfilingSafe();
  }

  /**
   * @return the value of the allocation profiling setting, whether the Datadog profiler can do it
   *     or not, see {@link #isAllocationProfilingEnabled(ConfigProvider)}
   */
  public static boolean getAllocationProfilingSetting(ConfigProvider configProvider) {
    return getBoolean(
        configProvider,
        PROFILING_ALLOCATION_ENABLED,
        isJmethodIDSafe(),
        PROFILING_DATADOG_PROFILER_ALLOC_ENABLED);
  }

  public static boolean isAllocationProfilingEnabled(ConfigProvider configProvider) {
    // JVMTI Allocation Sampler is available since Java 11
    if (JavaVirtualMachine.isJavaVersionAtLeast(11)) {
      boolean dflt = isJmethodIDSafe();
      boolean enableDdprofAlloc = getAllocationProfilingSetting(configProvider);

      if (!dflt && enableDdprofAlloc) {
        log.warn(
            "Allocation profiling was enabled although it is not considered stable on this JVM version.");
      }
      return enableDdprofAlloc;
    }
    return false;
  }

  public static boolean isAllocationProfilingEnabled() {
    return isAllocationProfilingEnabled(ConfigProvider.getInstance());
  }

  /**
   * @return the value of the live heap profiling setting, whichever profiler does it, see {@link
   *     #isMemoryLeakProfilingEnabled(datadog.trace.api.profiling.DatadogProfilerConfig,
   *     ConfigProvider)} for the Datadog profiler
   */
  public static boolean getHeapProfilingSetting(ConfigProvider configProvider) {
    return configProvider.getBoolean(PROFILING_HEAP_ENABLED, isMemoryLeakProfilingSafe());
  }

  public static int getStackDepth(ConfigProvider configProvider) {
    return getInteger(
        configProvider,
        PROFILING_STACKDEPTH,
        PROFILING_STACKDEPTH_DEFAULT,
        PROFILING_DATADOG_PROFILER_STACKDEPTH);
  }

  public static int getStackDepth() {
    return getStackDepth(ConfigProvider.getInstance());
  }

  public static boolean isEndpointTrackingEnabled() {
    return isEndpointTrackingEnabled(ConfigProvider.getInstance());
  }

  public static boolean isEndpointTrackingEnabled(ConfigProvider configProvider) {
    return getBoolean(
        configProvider,
        ProfilingConfig.PROFILING_ENDPOINT_COLLECTION_ENABLED,
        ProfilingConfig.PROFILING_ENDPOINT_COLLECTION_ENABLED_DEFAULT);
  }

  public static boolean isQueueTimeEnabled() {
    return isQueueTimeEnabled(ConfigProvider.getInstance());
  }

  public static boolean isQueueTimeEnabled(ConfigProvider configProvider) {
    return getBoolean(
        configProvider, PROFILING_QUEUEING_TIME_ENABLED, PROFILING_QUEUEING_TIME_ENABLED_DEFAULT);
  }

  public static Set<String> getContextAttributes(ConfigProvider configProvider) {
    return configProvider.getSet(PROFILING_CONTEXT_ATTRIBUTES, Collections.emptySet());
  }

  public static boolean isQueueingTimeEnabled() {
    return isQueueingTimeEnabled(ConfigProvider.getInstance());
  }

  public static boolean isQueueingTimeEnabled(ConfigProvider configProvider) {
    return configProvider.getBoolean(
        PROFILING_QUEUEING_TIME_ENABLED, PROFILING_QUEUEING_TIME_ENABLED_DEFAULT);
  }

  public static boolean isSpanNameContextAttributeEnabled() {
    return isSpanNameContextAttributeEnabled(ConfigProvider.getInstance());
  }

  public static boolean isSpanNameContextAttributeEnabled(ConfigProvider configProvider) {
    return configProvider.getBoolean(PROFILING_CONTEXT_ATTRIBUTES_SPAN_NAME_ENABLED, true);
  }

  public static boolean isResourceNameContextAttributeEnabled(ConfigProvider configProvider) {
    return configProvider.getBoolean(PROFILING_CONTEXT_ATTRIBUTES_RESOURCE_NAME_ENABLED, false);
  }

  public static boolean isTrackingGenerations(ConfigProvider configProvider) {
    return getBoolean(
        configProvider, PROFILING_HEAP_TRACK_GENERATIONS, PROFILING_HEAP_TRACK_GENERATIONS_DEFAULT);
  }

  public static String getString(ConfigProvider configProvider, String key, String defaultValue) {
    return configProvider.getString(key, configProvider.getString(normalizeKey(key), defaultValue));
  }

  public static String getString(ConfigProvider configProvider, String key) {
    return configProvider.getString(key, configProvider.getString(normalizeKey(key)));
  }

  public static boolean getBoolean(
      ConfigProvider configProvider, String key, boolean defaultValue, String... aliases) {
    return configProvider.getBoolean(
        key, configProvider.getBoolean(normalizeKey(key), defaultValue), aliases);
  }

  public static boolean getBoolean(ConfigProvider configProvider, String key) {
    return configProvider.getBoolean(key, configProvider.getBoolean(normalizeKey(key), false));
  }

  public static int getInteger(
      ConfigProvider configProvider, String key, int defaultValue, String... aliases) {
    return configProvider.getInteger(
        key, configProvider.getInteger(normalizeKey(key), defaultValue), aliases);
  }

  public static int getInteger(ConfigProvider configProvider, String key) {
    return configProvider.getInteger(key, configProvider.getInteger(normalizeKey(key), -1));
  }

  public static long getLong(
      ConfigProvider configProvider, String key, long defaultValue, String... aliases) {
    return configProvider.getLong(
        key, configProvider.getLong(normalizeKey(key), defaultValue), aliases);
  }

  public static long getLong(ConfigProvider configProvider, String key) {
    return configProvider.getLong(key, configProvider.getLong(normalizeKey(key), -1));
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
      datadog.trace.api.profiling.DatadogProfilerConfig ddprof, ConfigProvider configProvider) {
    return ddprof.wallEnabled(isWallClockProfilerEnabledByDefault(configProvider));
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
    boolean isTracingEnabled = configProvider.getBoolean(TRACE_ENABLED, true);
    if (!isTracingEnabled) {
      return false;
    }
    return ddprof.wallContextFilter();
  }

  public static int getAllocationInterval(
      datadog.trace.api.profiling.DatadogProfilerConfig ddprof) {
    return ddprof.allocationInterval();
  }

  public static boolean isMemoryLeakProfilingEnabled(
      datadog.trace.api.profiling.DatadogProfilerConfig ddprof, ConfigProvider configProvider) {
    boolean unifiedEnabled = getHeapProfilingSetting(configProvider);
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

  private static String normalizeKey(String key) {
    return key.replace(".ddprof.", ".async.");
  }
}
