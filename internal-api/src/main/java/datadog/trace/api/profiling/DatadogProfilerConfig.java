package datadog.trace.api.profiling;

import static datadog.config.Lifecycle.BUILD_TIME;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_DATADOG_PROFILER_ALLOC_INTERVAL_DEFAULT;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_DATADOG_PROFILER_CPU_ENABLED_DEFAULT;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_DATADOG_PROFILER_CPU_INTERVAL_DEFAULT;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_DATADOG_PROFILER_CSTACK_DEFAULT;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_DATADOG_PROFILER_JMETHODID_OPTIM_ENABLED_DEFAULT;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_DATADOG_PROFILER_LINE_NUMBERS_DEFAULT;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_DATADOG_PROFILER_LIVEHEAP_CAPACITY_DEFAULT;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_DATADOG_PROFILER_LIVEHEAP_SAMPLE_PERCENT_DEFAULT;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_DATADOG_PROFILER_LIVEHEAP_TRACK_HEAPSIZE_DEFAFULT;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_DATADOG_PROFILER_LOG_LEVEL_DEFAULT;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_DATADOG_PROFILER_SAFEMODE_DEFAULT;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_DATADOG_PROFILER_WALL_COLLAPSING_DEFAULT;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_DATADOG_PROFILER_WALL_CONTEXT_FILTER_DEFAULT;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_DATADOG_PROFILER_WALL_INTERVAL_DEFAULT;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import datadog.config.Derived;
import datadog.config.ValueParser;
import javax.annotation.Nullable;

/**
 * The settings of the Datadog profiler, the native profiling engine. Most of them were first named
 * after the async profiler: a {@code DD_PROFILING_ASYNC_*} key still applies when its {@code
 * DD_PROFILING_DDPROF_*} counterpart is not set. The wall clock switch decides which
 * instrumentations are applied, so it is build-time.
 */
@ConfigGroup
public abstract class DatadogProfilerConfig {
  /** The key of the Datadog profiler settings, to load them from a config. */
  public static final ConfigGroupKey<DatadogProfilerConfig> DATADOG_PROFILER_CONFIG_DESC =
      DatadogProfilerConfigDescriptor.INSTANCE;

  /** The largest live heap capacity the Datadog profiler supports. */
  static final int MAX_LIVE_HEAP_CAPACITY = 8192;

  /**
   * Tells whether the Datadog profiler is enabled, as set, else whether it is safe on this JVM.
   *
   * @return whether the Datadog profiler is configured on
   */
  // TODO(CFG-3) Declare no default in the registry: the default depends on the JVM
  @ConfigKey(value = "DD_PROFILING_DDPROF_ENABLED", defaultMethod = "defaultEnabled")
  public abstract boolean configuredEnabled();

  // TODO(CFG-1) Declare the DD_PROFILING_ASYNC_* keys as registry aliases of their
  // DD_PROFILING_DDPROF_* counterparts. Until then, the DDPROF keys default to unset so that an
  // unset DDPROF key falls back to its ASYNC key, and the derived values below apply the default
  // in code: telemetry reports a null default for the DDPROF keys.
  @ConfigKey(value = "DD_PROFILING_DDPROF_CPU_ENABLED", defaultMethod = "unsetBoolean")
  @Nullable
  abstract Boolean ddprofCpuEnabled();

  @ConfigKey(value = "DD_PROFILING_ASYNC_CPU_ENABLED", defaultMethod = "unsetBoolean")
  @Nullable
  abstract Boolean asyncCpuEnabled();

  @ConfigKey(value = "DD_PROFILING_DDPROF_CPU_INTERVAL_MS", defaultMethod = "unsetInteger")
  @Nullable
  abstract Integer ddprofCpuInterval();

  @ConfigKey(value = "DD_PROFILING_ASYNC_CPU_INTERVAL_MS", defaultMethod = "unsetInteger")
  @Nullable
  abstract Integer asyncCpuInterval();

  /**
   * Returns the path of a Datadog profiler library to load instead of the bundled one.
   *
   * @return the path, or {@code null} for the bundled library
   */
  @ConfigKey("DD_PROFILING_DDPROF_DEBUG_LIB")
  @Nullable
  public abstract String libPath();

  /**
   * Returns the directory the Datadog profiler library is extracted to.
   *
   * @return the directory, or {@code null} for the profiler temporary directory
   */
  @ConfigKey("DD_PROFILING_DDPROF_SCRATCH")
  @Nullable
  public abstract String scratch();

  /**
   * Returns the raw options passed to the Datadog profiler instead of the computed ones.
   *
   * @return the options, or {@code null} to compute them
   */
  @ConfigKey("DD_PROFILING_EXPERIMENTAL_DDPROF_OPTIONS")
  @Nullable
  public abstract String profilerOptions();

  @ConfigKey("DD_PROFILING_EXPERIMENTAL_DDPROF_SCHEDULING_EVENT")
  @Nullable
  abstract String ddprofSchedulingEvent();

  @ConfigKey("DD_PROFILING_EXPERIMENTAL_ASYNC_SCHEDULING_EVENT")
  @Nullable
  abstract String asyncSchedulingEvent();

  // TODO(CFG-4) Declare an int type in the registry
  @ConfigKey(
      value = "DD_PROFILING_EXPERIMENTAL_DDPROF_SCHEDULING_EVENT_INTERVAL",
      parser = IntegerParser.class)
  @Nullable
  abstract Integer ddprofSchedulingEventInterval();

  @ConfigKey("DD_PROFILING_EXPERIMENTAL_ASYNC_SCHEDULING_EVENT_INTERVAL")
  abstract int asyncSchedulingEventInterval();

  /**
   * Tells whether wall clock profiling is enabled, as set.
   *
   * @return the setting, or {@code null} if it is not set
   */
  // TODO(CFG-3) Declare no default in the registry: the Datadog profiler computes it
  @ConfigKey(
      value = "DD_PROFILING_DDPROF_WALL_ENABLED",
      lifecycle = BUILD_TIME,
      defaultMethod = "unsetBoolean")
  @Nullable
  public abstract Boolean configuredWallEnabled();

  @ConfigKey(value = "DD_PROFILING_ASYNC_WALL_ENABLED", defaultMethod = "unsetBoolean")
  @Nullable
  abstract Boolean asyncWallEnabled();

  @ConfigKey(value = "DD_PROFILING_DDPROF_WALL_INTERVAL_MS", defaultMethod = "unsetInteger")
  @Nullable
  abstract Integer ddprofWallInterval();

  @ConfigKey(value = "DD_PROFILING_ASYNC_WALL_INTERVAL_MS", defaultMethod = "unsetInteger")
  @Nullable
  abstract Integer asyncWallInterval();

  @ConfigKey(value = "DD_PROFILING_DDPROF_WALL_COLLAPSING", defaultMethod = "unsetBoolean")
  @Nullable
  abstract Boolean ddprofWallCollapsing();

  @ConfigKey(value = "DD_PROFILING_ASYNC_WALL_COLLAPSING", defaultMethod = "unsetBoolean")
  @Nullable
  abstract Boolean asyncWallCollapsing();

  @ConfigKey(value = "DD_PROFILING_DDPROF_WALL_CONTEXT_FILTER", defaultMethod = "unsetBoolean")
  @Nullable
  abstract Boolean ddprofWallContextFilter();

  @ConfigKey(value = "DD_PROFILING_ASYNC_WALL_CONTEXT_FILTER", defaultMethod = "unsetBoolean")
  @Nullable
  abstract Boolean asyncWallContextFilter();

  @ConfigKey(value = "DD_PROFILING_DDPROF_ALLOC_INTERVAL", defaultMethod = "unsetInteger")
  @Nullable
  abstract Integer ddprofAllocationInterval();

  @ConfigKey(value = "DD_PROFILING_ASYNC_ALLOC_INTERVAL", defaultMethod = "unsetInteger")
  @Nullable
  abstract Integer asyncAllocationInterval();

  // TODO(CFG-3) Declare no default in the registry: the Datadog profiler computes it
  @ConfigKey(value = "DD_PROFILING_DDPROF_LIVEHEAP_ENABLED", defaultMethod = "unsetBoolean")
  @Nullable
  abstract Boolean ddprofLiveHeapEnabled();

  @ConfigKey(value = "DD_PROFILING_ASYNC_LIVEHEAP_ENABLED", defaultMethod = "unsetBoolean")
  @Nullable
  abstract Boolean asyncLiveHeapEnabled();

  @ConfigKey(
      value = "DD_PROFILING_DDPROF_LIVEHEAP_TRACK_SIZE_ENABLED",
      defaultMethod = "unsetBoolean")
  @Nullable
  abstract Boolean ddprofLiveHeapTrackSizeEnabled();

  @ConfigKey(
      value = "DD_PROFILING_ASYNC_LIVEHEAP_TRACK_SIZE_ENABLED",
      defaultMethod = "unsetBoolean")
  @Nullable
  abstract Boolean asyncLiveHeapTrackSizeEnabled();

  @ConfigKey(value = "DD_PROFILING_DDPROF_LIVEHEAP_SAMPLE_PERCENT", defaultMethod = "unsetInteger")
  @Nullable
  abstract Integer ddprofLiveHeapSamplePercent();

  @ConfigKey(value = "DD_PROFILING_ASYNC_LIVEHEAP_SAMPLE_PERCENT", defaultMethod = "unsetInteger")
  @Nullable
  abstract Integer asyncLiveHeapSamplePercent();

  /**
   * Returns the live heap sampling interval, as set.
   *
   * @return the interval, in bytes, or {@code null} if it is not set
   */
  // TODO(CFG-4) Declare a long type in the registry
  @ConfigKey(value = "DD_PROFILING_DDPROF_LIVEHEAP_INTERVAL", parser = LongParser.class)
  @Nullable
  public abstract Long configuredLiveHeapInterval();

  // TODO(CFG-3) Declare no default in the registry: the Datadog profiler computes it from the heap
  @ConfigKey(value = "DD_PROFILING_ASYNC_LIVEHEAP_INTERVAL", defaultMethod = "unsetLong")
  @Nullable
  abstract Long asyncLiveHeapInterval();

  @ConfigKey(value = "DD_PROFILING_DDPROF_LIVEHEAP_CAPACITY", defaultMethod = "unsetInteger")
  @Nullable
  abstract Integer ddprofLiveHeapCapacity();

  @ConfigKey(value = "DD_PROFILING_ASYNC_LIVEHEAP_CAPACITY", defaultMethod = "unsetInteger")
  @Nullable
  abstract Integer asyncLiveHeapCapacity();

  /**
   * Tells whether native memory allocations are profiled.
   *
   * @return whether native memory profiling is enabled
   */
  @ConfigKey("DD_PROFILING_EXPERIMENTAL_DDPROF_NATIVEMEM_ENABLED")
  public abstract boolean nativeMemoryEnabled();

  /**
   * Returns the sampling interval of the native memory allocations.
   *
   * @return the interval, in bytes
   */
  @ConfigKey("DD_PROFILING_EXPERIMENTAL_DDPROF_NATIVEMEM_INTERVAL")
  public abstract int nativeMemoryInterval();

  /**
   * Tells whether native socket I/O is profiled.
   *
   * @return whether native socket profiling is enabled
   */
  @ConfigKey("DD_PROFILING_EXPERIMENTAL_DDPROF_NATIVESOCKET_ENABLED")
  public abstract boolean nativeSocketEnabled();

  /**
   * Returns the sampling interval of the native socket I/O.
   *
   * @return the interval, or {@code null} for the Datadog profiler default
   */
  @ConfigKey("DD_PROFILING_EXPERIMENTAL_DDPROF_NATIVESOCKET_INTERVAL")
  @Nullable
  public abstract String nativeSocketInterval();

  @ConfigKey(value = "DD_PROFILING_DDPROF_SAFEMODE", defaultMethod = "unsetInteger")
  @Nullable
  abstract Integer ddprofSafeMode();

  @ConfigKey(value = "DD_PROFILING_ASYNC_SAFEMODE", defaultMethod = "unsetInteger")
  @Nullable
  abstract Integer asyncSafeMode();

  @ConfigKey(value = "DD_PROFILING_DDPROF_CSTACK", defaultMethod = "unsetString")
  @Nullable
  abstract String ddprofCStack();

  @ConfigKey(value = "DD_PROFILING_ASYNC_CSTACK", defaultMethod = "unsetString")
  @Nullable
  abstract String asyncCStack();

  @ConfigKey(value = "DD_PROFILING_DDPROF_LINENUMBERS", defaultMethod = "unsetBoolean")
  @Nullable
  abstract Boolean ddprofLineNumbers();

  @ConfigKey(value = "DD_PROFILING_ASYNC_LINENUMBERS", defaultMethod = "unsetBoolean")
  @Nullable
  abstract Boolean asyncLineNumbers();

  @ConfigKey(value = "DD_PROFILING_DDPROF_LOGLEVEL", defaultMethod = "unsetString")
  @Nullable
  abstract String ddprofLogLevel();

  @ConfigKey(value = "DD_PROFILING_ASYNC_LOGLEVEL", defaultMethod = "unsetString")
  @Nullable
  abstract String asyncLogLevel();

  @ConfigKey(
      value = "DD_PROFILING_EXPERIMENTAL_DDPROF_JMETHODID_OPTIM_ENABLED",
      defaultMethod = "unsetBoolean")
  @Nullable
  abstract Boolean ddprofJmethodIdOptimEnabled();

  @ConfigKey(
      value = "DD_PROFILING_EXPERIMENTAL_ASYNC_JMETHODID_OPTIM_ENABLED",
      defaultMethod = "unsetBoolean")
  @Nullable
  abstract Boolean asyncJmethodIdOptimEnabled();

  /**
   * Tells whether allocation profiling is enabled by its Datadog profiler name, as set. {@code
   * DD_PROFILING_ALLOCATION_ENABLED} reads it as an alias.
   *
   * @return whether Datadog profiler allocation profiling is enabled
   */
  @ConfigKey("DD_PROFILING_DDPROF_ALLOC_ENABLED")
  public abstract boolean configuredAllocationEnabled();

  /**
   * Returns the stack depth of the Datadog profiler, as set. {@code DD_PROFILING_STACKDEPTH} reads
   * it as an alias.
   *
   * @return the stack depth, or {@code null} if it is not set
   */
  @ConfigKey("DD_PROFILING_DDPROF_STACKDEPTH")
  @Nullable
  public abstract String configuredStackDepth();

  /**
   * Tells whether the live heap profiler tracks the generations of the objects.
   *
   * @return whether generation tracking is enabled
   */
  @ConfigKey("DD_PROFILING_HEAP_TRACK_GENERATIONS")
  public abstract boolean trackGenerations();

  /**
   * Tells whether CPU profiling is enabled.
   *
   * @return whether CPU profiling is enabled
   */
  @Derived
  public boolean cpuEnabled() {
    return firstSet(
        ddprofCpuEnabled(), asyncCpuEnabled(), PROFILING_DATADOG_PROFILER_CPU_ENABLED_DEFAULT);
  }

  /**
   * Returns the CPU sampling interval.
   *
   * @return the interval, in milliseconds
   */
  @Derived
  public int cpuInterval() {
    return firstSet(
        ddprofCpuInterval(), asyncCpuInterval(), PROFILING_DATADOG_PROFILER_CPU_INTERVAL_DEFAULT);
  }

  /**
   * Returns the event that drives CPU sampling instead of the CPU clock.
   *
   * @return the event, or {@code null} for the CPU clock
   */
  @Derived
  @Nullable
  public String schedulingEvent() {
    String event = ddprofSchedulingEvent();
    return event != null ? event : asyncSchedulingEvent();
  }

  /**
   * Returns the sampling interval of the scheduling event.
   *
   * @return the interval, or a negative value for the Datadog profiler default
   */
  @Derived
  public int schedulingEventInterval() {
    Integer interval = ddprofSchedulingEventInterval();
    return interval != null ? interval : asyncSchedulingEventInterval();
  }

  /**
   * Tells whether wall clock profiling is enabled.
   *
   * @param enabledByDefault whether it is enabled when not set
   * @return whether wall clock profiling is enabled
   */
  public boolean wallEnabled(boolean enabledByDefault) {
    Boolean enabled = configuredWallEnabled();
    if (enabled == null) {
      enabled = asyncWallEnabled();
    }
    return enabled != null ? enabled : enabledByDefault;
  }

  /**
   * Returns the wall clock sampling interval.
   *
   * @return the interval, in milliseconds
   */
  @Derived
  public int wallInterval() {
    return firstSet(
        ddprofWallInterval(),
        asyncWallInterval(),
        PROFILING_DATADOG_PROFILER_WALL_INTERVAL_DEFAULT);
  }

  /**
   * Tells whether consecutive wall clock samples of an idle thread are collapsed.
   *
   * @return whether wall clock collapsing is enabled
   */
  @Derived
  public boolean wallCollapsing() {
    return firstSet(
        ddprofWallCollapsing(),
        asyncWallCollapsing(),
        PROFILING_DATADOG_PROFILER_WALL_COLLAPSING_DEFAULT);
  }

  /**
   * Tells whether wall clock profiling only samples the threads with a tracing context, as set.
   *
   * @return the context filter setting
   */
  @Derived
  public boolean wallContextFilter() {
    return firstSet(
        ddprofWallContextFilter(),
        asyncWallContextFilter(),
        PROFILING_DATADOG_PROFILER_WALL_CONTEXT_FILTER_DEFAULT);
  }

  /**
   * Returns the allocation sampling interval.
   *
   * @return the interval, in bytes
   */
  @Derived
  public int allocationInterval() {
    return firstSet(
        ddprofAllocationInterval(),
        asyncAllocationInterval(),
        PROFILING_DATADOG_PROFILER_ALLOC_INTERVAL_DEFAULT);
  }

  /**
   * Tells whether the Datadog profiler profiles the live heap.
   *
   * @param enabledByDefault whether it is enabled when not set
   * @return whether live heap profiling is enabled
   */
  public boolean liveHeapEnabled(boolean enabledByDefault) {
    Boolean enabled = ddprofLiveHeapEnabled();
    if (enabled == null) {
      enabled = asyncLiveHeapEnabled();
    }
    return enabled != null ? enabled : enabledByDefault;
  }

  /**
   * Tells whether the live heap size is tracked.
   *
   * @return whether live heap size tracking is enabled
   */
  @Derived
  public boolean liveHeapTrackSizeEnabled() {
    return firstSet(
        ddprofLiveHeapTrackSizeEnabled(),
        asyncLiveHeapTrackSizeEnabled(),
        PROFILING_DATADOG_PROFILER_LIVEHEAP_TRACK_HEAPSIZE_DEFAFULT);
  }

  /**
   * Returns the percentage of allocation samples the live heap profiler tracks.
   *
   * @return the percentage
   */
  @Derived
  public int liveHeapSamplePercent() {
    return firstSet(
        ddprofLiveHeapSamplePercent(),
        asyncLiveHeapSamplePercent(),
        PROFILING_DATADOG_PROFILER_LIVEHEAP_SAMPLE_PERCENT_DEFAULT);
  }

  /**
   * Returns the live heap sampling interval.
   *
   * @param defaultInterval the interval when not set
   * @return the interval, in bytes
   */
  public long liveHeapInterval(long defaultInterval) {
    Long interval = configuredLiveHeapInterval();
    if (interval == null) {
      interval = asyncLiveHeapInterval();
    }
    return interval != null ? interval : defaultInterval;
  }

  /**
   * Returns the number of objects the live heap profiler tracks.
   *
   * @return the capacity, between 0 and the largest one the Datadog profiler supports
   */
  @Derived
  public int liveHeapCapacity() {
    int capacity =
        firstSet(
            ddprofLiveHeapCapacity(),
            asyncLiveHeapCapacity(),
            PROFILING_DATADOG_PROFILER_LIVEHEAP_CAPACITY_DEFAULT);
    return Math.max(0, Math.min(MAX_LIVE_HEAP_CAPACITY, capacity));
  }

  /**
   * Returns the safe mode of the Datadog profiler stack walking.
   *
   * @return the safe mode bits
   */
  @Derived
  public int safeMode() {
    return firstSet(ddprofSafeMode(), asyncSafeMode(), PROFILING_DATADOG_PROFILER_SAFEMODE_DEFAULT);
  }

  /**
   * Returns how native stacks are walked, as set.
   *
   * @return the native stack mode, such as {@code vm}, {@code dwarf} or {@code no}
   */
  @Derived
  public String cstack() {
    return firstSet(ddprofCStack(), asyncCStack(), PROFILING_DATADOG_PROFILER_CSTACK_DEFAULT);
  }

  /**
   * Tells whether samples record line numbers.
   *
   * @return whether line numbers are recorded
   */
  @Derived
  public boolean lineNumbers() {
    return firstSet(
        ddprofLineNumbers(), asyncLineNumbers(), PROFILING_DATADOG_PROFILER_LINE_NUMBERS_DEFAULT);
  }

  /**
   * Returns the log level of the Datadog profiler.
   *
   * @return the log level
   */
  @Derived
  public String logLevel() {
    return firstSet(
        ddprofLogLevel(), asyncLogLevel(), PROFILING_DATADOG_PROFILER_LOG_LEVEL_DEFAULT);
  }

  /**
   * Tells whether the jmethodID optimization is enabled.
   *
   * @return whether the optimization is enabled
   */
  @Derived
  public boolean jmethodIdOptimEnabled() {
    return firstSet(
        ddprofJmethodIdOptimEnabled(),
        asyncJmethodIdOptimEnabled(),
        PROFILING_DATADOG_PROFILER_JMETHODID_OPTIM_ENABLED_DEFAULT);
  }

  /**
   * Tells whether the Datadog profiler is considered safe on this JVM, which enables it by default.
   *
   * @return whether the Datadog profiler is safe here
   */
  static boolean defaultEnabled() {
    return DatadogProfilerEnvironment.isSafe();
  }

  private static <T> T firstSet(@Nullable T main, @Nullable T legacy, T defaultValue) {
    if (main != null) {
      return main;
    }
    return legacy != null ? legacy : defaultValue;
  }

  @Nullable
  static String unsetString() {
    return null;
  }

  @Nullable
  static Boolean unsetBoolean() {
    return null;
  }

  @Nullable
  static Integer unsetInteger() {
    return null;
  }

  @Nullable
  static Long unsetLong() {
    return null;
  }

  /** Parses an integer declared as a string. */
  public static final class IntegerParser implements ValueParser<Integer> {
    @Override
    public Integer parse(String value) {
      return Integer.valueOf(value.trim());
    }
  }

  /** Parses a long declared as a string. */
  public static final class LongParser implements ValueParser<Long> {
    @Override
    public Long parse(String value) {
      return Long.valueOf(value.trim());
    }
  }
}
