package datadog.trace.api.profiling;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_JFR_REPOSITORY_BASE_DEFAULT;
import static datadog.trace.api.profiling.ProfilingConfig.items;
import static java.util.Collections.unmodifiableList;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import datadog.config.Derived;
import java.util.ArrayList;
import java.util.List;
import javax.annotation.Nullable;

/** The settings of the JFR profiler: its recordings, their events and their repository. */
@ConfigGroup
public abstract class JfrProfilerConfig {
  /** The key of the JFR profiler settings, to load them from a config. */
  public static final ConfigGroupKey<JfrProfilerConfig> JFR_PROFILER_CONFIG_DESC =
      JfrProfilerConfigDescriptor.INSTANCE;

  /**
   * Tells whether the JFR profiler is disabled, for debugging.
   *
   * @return whether JFR is disabled
   */
  @ConfigKey("DD_PROFILING_DEBUG_JFR_DISABLED")
  public abstract boolean disabled();

  /**
   * Returns the base directory of the JFR repository, a deprecated setting that the profiler
   * temporary directory replaces.
   *
   * @return the directory
   */
  // TODO(CFG-3) Declare no default in the registry: the default is in the JVM temporary directory
  @ConfigKey(value = "DD_PROFILING_JFR_REPOSITORY_BASE", defaultMethod = "defaultRepositoryBase")
  public abstract String repositoryBase();

  /**
   * Returns the largest size of the JFR repository.
   *
   * @return the size, in bytes
   */
  @ConfigKey("DD_PROFILING_JFR_REPOSITORY_MAXSIZE")
  public abstract int repositoryMaxSize();

  // TODO(CFG-2) Bind the lists below as List<String> once the configuration registry declares
  // them as arrays instead of strings.
  @ConfigKey("DD_PROFILING_ENABLED_EVENTS")
  @Nullable
  abstract String configuredEnabledEvents();

  @ConfigKey("DD_PROFILING_DISABLED_EVENTS")
  @Nullable
  abstract String configuredDisabledEvents();

  /**
   * Tells whether the heap histogram events are recorded.
   *
   * @return whether the heap histogram is enabled
   */
  @ConfigKey("DD_PROFILING_HEAP_HISTOGRAM_ENABLED")
  public abstract boolean heapHistogramEnabled();

  /**
   * Returns when the heap histogram is taken.
   *
   * @return the mode, {@code periodic} or {@code aftergc}
   */
  @ConfigKey("DD_PROFILING_HEAP_HISTOGRAM_MODE")
  public abstract String heapHistogramMode();

  /**
   * Tells whether the memory mappings of the process are recorded.
   *
   * @return whether smaps collection is enabled
   */
  @ConfigKey("DD_PROFILING_SMAP_COLLECTION_ENABLED")
  public abstract boolean smapCollectionEnabled();

  /**
   * Tells whether the memory mappings of the process are recorded aggregated.
   *
   * @return whether aggregated smaps collection is enabled
   */
  @ConfigKey("DD_PROFILING_SMAP_AGGREGATION_ENABLED")
  public abstract boolean smapAggregationEnabled();

  /**
   * Returns the JFR events to enable over the recording settings.
   *
   * @return the unmodifiable event names
   */
  @Derived
  public List<String> enabledEvents() {
    return eventNames(configuredEnabledEvents());
  }

  /**
   * Returns the JFR events to disable over the recording settings.
   *
   * @return the unmodifiable event names
   */
  @Derived
  public List<String> disabledEvents() {
    return eventNames(configuredDisabledEvents());
  }

  private static List<String> eventNames(@Nullable String value) {
    List<String> names = new ArrayList<>(items(value));
    names.removeIf(String::isEmpty);
    return unmodifiableList(names);
  }

  static String defaultRepositoryBase() {
    return PROFILING_JFR_REPOSITORY_BASE_DEFAULT;
  }
}
