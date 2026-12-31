package com.datadog.profiling.remoteconfig;

import static java.util.Collections.unmodifiableMap;
import datadog.trace.api.internal.VisibleForTesting;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The profiling features that remote config can enable or disable, as set by the {@code profilers}
 * section of an {@code APM_PROFILING} payload, e.g. {@code
 * {"profilers":{"cpuTime":true,"wallTime":false}}}, and the settings it can change, as set by its
 * {@code settings} section, e.g. {@code {"settings":{"uploadInterval":30}}}.
 *
 * <p>A feature or setting the payload doesn't mention is not set: it takes the value of a lower
 * priority configuration, see {@link RemoteConfigurationStack}, or, if none sets it, the local one.
 * The settings of other tracers, e.g. {@code maxStackDepth}, are ignored.
 */
public final class RemoteConfiguration {
  /**
   * The features that can be set remotely, with their names in the payload.
   */
  public enum Feature {
    CPU_TIME("cpuTime"),
    WALL_TIME("wallTime"),
    /**
     * Samples the live heap objects.
     */
    HEAP_OBJECTS("heapObjects"),
    /**
     * Tracks the size of the live heap. It is part of live heap profiling, so it samples the live
     * heap objects too, even when {@link #HEAP_OBJECTS} is disabled.
     */
    HEAP_SIZE("heapSize"),
    ALLOCATIONS("allocations");
    private final String jsonName;

    Feature(String jsonName) {
      this.jsonName = jsonName;
    }
  }

  private static final String UPLOAD_INTERVAL = "uploadInterval";
  /**
   * The longest upload interval, in seconds, longer ones are lowered to it: the JFR recording keeps
   * its chunks for 5 minutes, so with a longer one, the oldest events of a profile could be dropped
   * before it is uploaded.
   */
  static final int MAX_UPLOAD_INTERVAL_SECONDS = 300;
  /**
   * The shortest upload interval, in seconds, shorter ones are raised to it: the samplers that
   * limit the events of each profile only keep that limit on average, which takes enough of their
   * 500 ms windows per profile.
   */
  static final int MIN_UPLOAD_INTERVAL_SECONDS = 10;
  /**
   * A configuration that sets no feature nor setting.
   */
  public static final RemoteConfiguration EMPTY =
      new RemoteConfiguration(new EnumMap<>(Feature.class), null);
  /**
   * Only the features that are set.
   */
  private final Map<Feature, Boolean> values;
  /**
   * How often to upload the profiles, in seconds, or null if this doesn't set it.
   */
  private final Integer uploadIntervalSeconds;

  private RemoteConfiguration(Map<Feature, Boolean> values, Integer uploadIntervalSeconds) {
    this.values = unmodifiableMap(values);
    this.uploadIntervalSeconds = uploadIntervalSeconds;
  }

  /**
   * A configuration that sets the given features.
   */
  public static RemoteConfiguration of(Map<Feature, Boolean> values) {
    return of(values, null);
  }

  /**
   * A configuration that sets the given features and upload interval.
   *
   * @param uploadIntervalSeconds how often to upload the profiles, in seconds, or null to not set
   *     it
   */
  public static RemoteConfiguration of(Map<Feature, Boolean> values, Integer uploadIntervalSeconds) {
    if (values.isEmpty() && uploadIntervalSeconds == null) {
      return EMPTY;
    }
    // EnumMap's copy constructor rejects an empty map that is not an EnumMap
    Map<Feature, Boolean> copy = new EnumMap<>(Feature.class);
    copy.putAll(values);
    return new RemoteConfiguration(copy, uploadIntervalSeconds);
  }

  /**
   * Reads the {@code profilers} section of a payload, ignoring what is wrong with it: features that
   * are missing, unknown or not a boolean are not set. Unlike {@link #parse(Map, List)}, it can't
   * tell a payload that is not a profiling config from one that sets no feature: both give {@link
   * #EMPTY}.
   */
  @VisibleForTesting
  public static RemoteConfiguration parse(String json) {
    List<String> problems = new ArrayList<>();
    Map<String, Object> payload = ApmProfilingPayload.read(json, problems);
    RemoteConfiguration parsed = payload == null ? null : parse(payload, problems);
    return parsed == null ? EMPTY : parsed;
  }

  /**
   * Reads the {@code profilers} and {@code settings} sections of a payload, and reports what is
   * wrong with them. Valid features and settings still apply when others are not.
   *
   * @param payload the payload, see {@link ApmProfilingPayload#read}
   * @param problems receives a description of each thing that is invalid
   * @return the configuration, or null when the payload is not a usable profiling config: it has
   *     neither a usable {@code profilers} section nor a valid {@code uploadInterval}. The shared
   *     {@code APM_PROFILING} product may carry other payloads, and a {@code profilers} section is
   *     not usable when it is not an object, or sets features but none that this tracer knows
   *     validly, e.g. only invalid values, typos, or features of a newer tracer, which are
   *     reported. Taking such a payload for one that sets nothing would start a profiler enabled
   *     with 'ready' with the local configuration, and would replace an older configuration of the
   *     same priority. An empty {@code profilers} section is a configuration that sets nothing, and
   *     sections that set known features or settings ignore the unknown ones, e.g. the settings of
   *     other tracers. An invalid {@code settings} section or {@code uploadInterval} is reported,
   *     and doesn't drop a usable {@code profilers} section
   */
  static RemoteConfiguration parse(Map<String, Object> payload, List<String> problems) {
    Map<Feature, Boolean> values = new EnumMap<>(Feature.class);
    boolean usableProfilers =
        payload.containsKey("profilers")
        && parseProfilers(payload.get("profilers"), values, problems);
    Integer uploadInterval = payload.containsKey("settings")
        ? parseUploadInterval(payload.get("settings"), problems)
        : null;
    if (!usableProfilers && uploadInterval == null) {
      return null;
    }
    return of(values, uploadInterval);
  }

  /**
   * Reads the {@code uploadInterval} of the {@code settings} section. A positive interval out of
   * {@link #MIN_UPLOAD_INTERVAL_SECONDS} to {@link #MAX_UPLOAD_INTERVAL_SECONDS} is clamped to that
   * range, like the other tracers clamp it to their minimum, and is not a problem.
   *
   * @return the interval in seconds, or null if it is not set or invalid, which is reported
   */
  private static Integer parseUploadInterval(Object settings, List<String> problems) {
    if (!(settings instanceof Map)) {
      problems.add("settings is not an object");
      return null;
    }
    Map<?, ?> section = (Map<?, ?>) settings;
    if (!section.containsKey(UPLOAD_INTERVAL)) {
      return null;
    }
    Object value = section.get(UPLOAD_INTERVAL);
    if (!(value instanceof Integer) || (Integer) value <= 0) {
      problems.add("settings." + UPLOAD_INTERVAL + " is not a positive integer");
      return null;
    }
    return Math.min(
        Math.max((Integer) value, MIN_UPLOAD_INTERVAL_SECONDS),
        MAX_UPLOAD_INTERVAL_SECONDS
    );
  }

  /**
   * Reads the {@code profilers} section into {@code values}.
   *
   * @return false if it is not an object, or sets features but none that this tracer knows validly
   */
  private static boolean parseProfilers(
      Object profilers,
      Map<Feature, Boolean> values,
      List<String> problems
  ) {
    if (!(profilers instanceof Map)) {
      problems.add("profilers is not an object");
      return false;
    }
    Map<?, ?> section = (Map<?, ?>) profilers;
    boolean anyInvalid = false;
    for (Feature feature : Feature.values()) {
      if (!section.containsKey(feature.jsonName)) {
        continue;
      }
      Object value = section.get(feature.jsonName);
      if (value instanceof Boolean) {
        values.put(feature, (Boolean) value);
      } else {
        problems.add("profilers." + feature.jsonName + " is not a boolean");
        anyInvalid = true;
      }
    }
    if (values.isEmpty() && (anyInvalid || !section.isEmpty())) {
      if (!anyInvalid) {
        // e.g. a typo, or only features of a newer tracer: still no known feature to apply
        problems.add("profilers sets no known feature");
      }
      return false;
    }
    return true;
  }

  /**
   * @return whether the feature is enabled or disabled, or null if this doesn't set it
   */
  public Boolean get(Feature feature) {
    return values.get(feature);
  }

  /**
   * @return how often to upload the profiles, in seconds, or null if this doesn't set it
   */
  public Integer getUploadIntervalSeconds() {
    return uploadIntervalSeconds;
  }

  /**
   * @return whether this sets no feature nor setting
   */
  public boolean isEmpty() {
    return values.isEmpty() && uploadIntervalSeconds == null;
  }

  /**
   * @return whether this sets all the remote configurable features, and disables them all
   */
  public boolean disablesEverything() {
    return values.size() == Feature.values().length && !values.containsValue(true);
  }

  /**
   * @param higher a configuration with a higher priority
   * @return a configuration where the features and settings that {@code higher} sets overwrite the
   *     ones of this
   */
  RemoteConfiguration overriddenBy(RemoteConfiguration higher) {
    if (higher.isEmpty()) {
      return this;
    }
    if (isEmpty()) {
      return higher;
    }
    Map<Feature, Boolean> merged = new EnumMap<>(Feature.class);
    merged.putAll(values);
    merged.putAll(higher.values);
    return new RemoteConfiguration(
        merged,
        higher.uploadIntervalSeconds != null ? higher.uploadIntervalSeconds : uploadIntervalSeconds
    );
  }

  @Override
  public boolean equals(Object o) {
    if (!(o instanceof RemoteConfiguration)) {
      return false;
    }
    RemoteConfiguration other = (RemoteConfiguration) o;
    return values.equals(other.values)
        && Objects.equals(uploadIntervalSeconds, other.uploadIntervalSeconds);
  }

  @Override
  public int hashCode() {
    return 31 * values.hashCode() + Objects.hashCode(uploadIntervalSeconds);
  }

  @Override
  public String toString() {
    return uploadIntervalSeconds == null
        ? values.toString()
        : values + ", uploadInterval=" + uploadIntervalSeconds + "s";
  }
}
