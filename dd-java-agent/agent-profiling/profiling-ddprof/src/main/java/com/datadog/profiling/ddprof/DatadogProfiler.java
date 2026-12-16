// Copyright 2026 Datadog, Inc.
package com.datadog.profiling.ddprof;

import static com.datadog.profiling.ddprof.DatadogProfilerConfig.enableJMethodIDOptim;
import static com.datadog.profiling.ddprof.DatadogProfilerConfig.getAllocationInterval;
import static com.datadog.profiling.ddprof.DatadogProfilerConfig.getCStack;
import static com.datadog.profiling.ddprof.DatadogProfilerConfig.getContextAttributes;
import static com.datadog.profiling.ddprof.DatadogProfilerConfig.getCpuInterval;
import static com.datadog.profiling.ddprof.DatadogProfilerConfig.getLiveHeapSamplePercent;
import static com.datadog.profiling.ddprof.DatadogProfilerConfig.getLogLevel;
import static com.datadog.profiling.ddprof.DatadogProfilerConfig.getNativeMemoryInterval;
import static com.datadog.profiling.ddprof.DatadogProfilerConfig.getNativeSocketInterval;
import static com.datadog.profiling.ddprof.DatadogProfilerConfig.getProfilerOptions;
import static com.datadog.profiling.ddprof.DatadogProfilerConfig.getSafeMode;
import static com.datadog.profiling.ddprof.DatadogProfilerConfig.getSchedulingEvent;
import static com.datadog.profiling.ddprof.DatadogProfilerConfig.getSchedulingEventInterval;
import static com.datadog.profiling.ddprof.DatadogProfilerConfig.getStackDepth;
import static com.datadog.profiling.ddprof.DatadogProfilerConfig.getWallCollapsing;
import static com.datadog.profiling.ddprof.DatadogProfilerConfig.getWallContextFilter;
import static com.datadog.profiling.ddprof.DatadogProfilerConfig.getWallInterval;
import static com.datadog.profiling.ddprof.DatadogProfilerConfig.getWallPrecheck;
import static com.datadog.profiling.ddprof.DatadogProfilerConfig.isAllocationProfilingEnabled;
import static com.datadog.profiling.ddprof.DatadogProfilerConfig.isCpuProfilerEnabled;
import static com.datadog.profiling.ddprof.DatadogProfilerConfig.isLiveHeapSizeTrackingEnabled;
import static com.datadog.profiling.ddprof.DatadogProfilerConfig.isMemoryLeakProfilingEnabled;
import static com.datadog.profiling.ddprof.DatadogProfilerConfig.isNativeMemoryProfilingEnabled;
import static com.datadog.profiling.ddprof.DatadogProfilerConfig.isNativeSocketProfilingEnabled;
import static com.datadog.profiling.ddprof.DatadogProfilerConfig.isResourceNameContextAttributeEnabled;
import static com.datadog.profiling.ddprof.DatadogProfilerConfig.isSpanNameContextAttributeEnabled;
import static com.datadog.profiling.ddprof.DatadogProfilerConfig.isTrackingGenerations;
import static com.datadog.profiling.ddprof.DatadogProfilerConfig.isWallClockProfilerEnabled;
import static com.datadog.profiling.ddprof.DatadogProfilerConfig.omitLineNumbers;
import static com.datadog.profiling.utils.ProfilingMode.ALLOCATION;
import static com.datadog.profiling.utils.ProfilingMode.CPU;
import static com.datadog.profiling.utils.ProfilingMode.LIVEHEAP_SIZE;
import static com.datadog.profiling.utils.ProfilingMode.MEMLEAK;
import static com.datadog.profiling.utils.ProfilingMode.NATIVEMEM;
import static com.datadog.profiling.utils.ProfilingMode.NATIVESOCKET;
import static com.datadog.profiling.utils.ProfilingMode.WALL;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_DETAILED_DEBUG_LOGGING;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_DETAILED_DEBUG_LOGGING_DEFAULT;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_QUEUEING_TIME_THRESHOLD_MILLIS;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_QUEUEING_TIME_THRESHOLD_MILLIS_DEFAULT;
import static datadog.trace.api.telemetry.LogCollector.SEND_TELEMETRY;
import static java.util.Collections.emptyMap;
import static java.util.Collections.unmodifiableMap;

import com.datadog.profiling.controller.OngoingRecording;
import com.datadog.profiling.utils.ProfilingMode;
import com.datadoghq.profiler.ContextSetter;
import com.datadoghq.profiler.JavaProfiler;
import com.datadoghq.profiler.TaskBlockBridge;
import datadog.environment.JavaVirtualMachine;
import datadog.libs.ddprof.DdprofLibraryLoader;
import datadog.trace.api.Config;
import datadog.trace.api.config.ProfilingConfig;
import datadog.trace.api.profiling.RecordingData;
import datadog.trace.api.profiling.TaskBlockInstrumentationConfig;
import datadog.trace.bootstrap.config.provider.ConfigProvider;
import datadog.trace.bootstrap.instrumentation.api.TaskWrapper;
import datadog.trace.util.Strings;
import datadog.trace.util.TempLocationManager;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * It is currently assumed that this class can be initialised early so that Datadog profiler's
 * thread filter captures all tracing activity, which means it must not be modified to depend on
 * JFR, so that it can be installed before tracing starts.
 */
public final class DatadogProfiler {
  private static final Logger log = LoggerFactory.getLogger(DatadogProfiler.class);

  private static final int[] EMPTY = new int[0];

  private static final String OPERATION = "_dd.trace.operation";
  private static final String RESOURCE = "_dd.trace.resource";

  static final String PROFILER_OPTIONS_WARNING =
      "The profiling.experimental.ddprof.options configuration directly modifies Datadog "
          + "profiler options, overrides conflicting derived options, and may cause unexpected "
          + "behavior.";

  private static final int MAX_NUM_ENDPOINTS = 8192;

  private final boolean detailedDebugLogging;

  /**
   * Creates a profiler API with default configuration, may result in loading the profiler native
   * library if that has not already happened, but this will not happen more than once. Applying
   * default configuration will not prevent overloading any setting that would not require reloading
   * the native library.
   *
   * @return a profiler with default configuration.
   */
  public static DatadogProfiler newInstance() {
    return newInstance(ConfigProvider.getInstance());
  }

  /**
   * Creates a new instance of the Datadog profiler API, may result in loading the profiler native
   * library if that has not already happened, but this will not happen more than once. The
   * underlying configuration for where to load the library from cannot be overridden by providing
   * config here, but all other properties can be changed.
   *
   * @param configProvider config
   * @return a profiler with the configuration applied.
   */
  public static DatadogProfiler newInstance(ConfigProvider configProvider) {
    return new DatadogProfiler(configProvider);
  }

  /**
   * Whether a recording is running in the native profiler, which all the instances share: the
   * profiling context integration has its own instance, and checks it to skip the work, e.g. queue
   * timing, whose events would have no recording to go to.
   */
  private static volatile boolean recordingActive;

  private final AtomicBoolean recordingFlag = new AtomicBoolean(false);
  private final JavaProfiler profiler;
  private final TaskBlockBridge taskBlockBridge;
  private final boolean virtualParkEnabled;

  /** Replaced by {@link #reconfigure}, read once per recording start. */
  private volatile RecordingSettings settings;

  /** Keeps the settings from changing while a recording is starting. */
  private final Object settingsLock = new Object();

  /**
   * The config-driven part of the profiling command, which can change between recordings. Context
   * attributes are not part of it since they can't be changed at runtime.
   */
  static final class RecordingSettings {
    /**
     * The last settings computed: remote config first checks a configuration for enabled modes,
     * then applies it, which would otherwise compute them, and log their warnings, twice.
     */
    private static volatile RecordingSettings last;

    final ConfigProvider configProvider;

    /**
     * The modes switched on ({@code true}) or off ({@code false}) over what {@link #configProvider}
     * enables, e.g. by remote config.
     */
    final Map<ProfilingMode, Boolean> modeOverrides;

    /** The experimental raw profiler options, which override the derived ones. */
    final String profilerOptions;

    /** The modes enabled by the config flags, which decide the derived command options. */
    final EnumSet<ProfilingMode> configuredProfilingModes;

    /** The configured modes adjusted by the profiler options, i.e. the modes actually in effect. */
    final EnumSet<ProfilingMode> profilingModes;

    private RecordingSettings(
        ConfigProvider configProvider,
        Map<ProfilingMode, Boolean> modeOverrides,
        String profilerOptions,
        EnumSet<ProfilingMode> configuredProfilingModes,
        EnumSet<ProfilingMode> profilingModes) {
      this.configProvider = configProvider;
      this.modeOverrides = modeOverrides;
      this.profilerOptions = profilerOptions;
      this.configuredProfilingModes = configuredProfilingModes;
      this.profilingModes = profilingModes;
    }

    /** The settings of the given configuration, computed again unless they are the last ones. */
    static RecordingSettings of(
        ConfigProvider configProvider, Map<ProfilingMode, Boolean> modeOverrides) {
      RecordingSettings settings = last;
      if (settings == null
          || settings.configProvider != configProvider
          || !settings.modeOverrides.equals(modeOverrides)) {
        settings = from(configProvider, modeOverrides);
        last = settings;
      }
      return settings;
    }

    static RecordingSettings from(ConfigProvider configProvider) {
      return from(configProvider, emptyMap());
    }

    /**
     * @param modeOverrides the modes to switch on or off over what the configuration enables.
     *     Unless it is overridden, {@link ProfilingMode#LIVEHEAP_SIZE} follows live heap profiling:
     *     it is enabled when {@link ProfilingMode#MEMLEAK} is, and the configuration tracks the
     *     size of the live heap. Switching it on also enables live heap profiling, even when {@code
     *     MEMLEAK} is switched off, since the profiler has no size-only mode.
     */
    static RecordingSettings from(
        ConfigProvider configProvider, Map<ProfilingMode, Boolean> callerModeOverrides) {
      // a copy, so that a caller changing its map afterwards can't change the settings, nor make a
      // reused map look like the one of the last settings, see of()
      final Map<ProfilingMode, Boolean> modeOverrides = copyOf(callerModeOverrides);
      final String profilerOptions = getProfilerOptions(configProvider);
      final EnumSet<ProfilingMode> configured = EnumSet.noneOf(ProfilingMode.class);
      if (isAllocationProfilingEnabled(configProvider)) {
        configured.add(ALLOCATION);
      }
      if (isMemoryLeakProfilingEnabled(configProvider)) {
        configured.add(MEMLEAK);
      }
      if (isCpuProfilerEnabled(configProvider)) {
        configured.add(CPU);
      }
      if (isWallClockProfilerEnabled(configProvider)) {
        configured.add(WALL);
      }
      if (isNativeMemoryProfilingEnabled(configProvider)) {
        configured.add(NATIVEMEM);
      }
      if (isNativeSocketProfilingEnabled(configProvider)) {
        configured.add(NATIVESOCKET);
      }
      for (Map.Entry<ProfilingMode, Boolean> override : modeOverrides.entrySet()) {
        if (override.getValue()) {
          configured.add(override.getKey());
        } else {
          configured.remove(override.getKey());
        }
      }
      Boolean liveHeapSize = modeOverrides.get(LIVEHEAP_SIZE);
      if (liveHeapSize == null
          && configured.contains(MEMLEAK)
          && isLiveHeapSizeTrackingEnabled(configProvider)) {
        configured.add(LIVEHEAP_SIZE);
      }
      final EnumSet<ProfilingMode> effective = EnumSet.copyOf(configured);
      applyProfilerOptionModes(effective, profilerOptions);
      return new RecordingSettings(
          configProvider, modeOverrides, profilerOptions, configured, effective);
    }

    /** An unmodifiable copy of the mode overrides. */
    private static Map<ProfilingMode, Boolean> copyOf(Map<ProfilingMode, Boolean> modeOverrides) {
      // an EnumMap can't be copied from another, empty, kind of map
      return modeOverrides.isEmpty() ? emptyMap() : unmodifiableMap(new EnumMap<>(modeOverrides));
    }
  }

  private final ContextSetter contextSetter;

  private final List<String> orderedContextAttributes;

  // True for each attribute slot that was configured by the application (e.g. foo, bar).
  // setTraceContext/clearTraceContext reset all custom slots; these app-owned slots are
  // re-applied afterwards via reapplyAppContext().
  private final boolean[] isAppOffset;

  private final boolean hasAppContext;

  /**
   * Per-thread snapshot of application attribute values. Lazily allocated; only threads that call
   * setContextValue for an app attribute ever allocate. Holds the String value for each slot;
   * reapply resolves each value's encoding through the process-wide value cache.
   */
  private final ThreadLocal<AppContextSnapshot> appContextValues = new ThreadLocal<>();

  private final ThreadLocal<ScopeStack> scopeStack = new ThreadLocal<>();

  /** Per-thread stack of pre-allocated save slots for {@link DatadogProfilingScope}. */
  static final class ScopeStack {
    private final int attrCount;
    AppContextSnapshot[] slots;
    int depth;

    ScopeStack(int attrCount) {
      this.attrCount = attrCount;
      slots = new AppContextSnapshot[8];
      for (int i = 0; i < slots.length; i++) {
        slots[i] = new AppContextSnapshot(attrCount);
      }
    }

    AppContextSnapshot borrow() {
      if (depth >= slots.length) {
        AppContextSnapshot[] grown = new AppContextSnapshot[slots.length * 2];
        System.arraycopy(slots, 0, grown, 0, slots.length);
        // Eagerly fill the newly added slots so every index is non-null.
        for (int i = slots.length; i < grown.length; i++) {
          grown[i] = new AppContextSnapshot(attrCount);
        }
        slots = grown;
      }
      return slots[depth++];
    }

    void release() {
      if (depth > 0) slots[--depth].reset();
    }
  }

  // Package-private so DatadogProfilingScope can hold a typed reference for save/restore.
  static final class AppContextSnapshot {
    // App-managed attribute values, indexed by slot. A value is written via
    // JavaProfiler.setContextValue, which resolves it through the process-wide value cache, so the
    // snapshot only needs the String value.
    private final String[] strings;
    // Count of slots with a non-null value; allows O(1) isEmpty().
    private int nonZeroCount;

    AppContextSnapshot(int size) {
      strings = new String[size];
    }

    void record(int offset, String value) {
      if (strings[offset] == null && value != null) {
        nonZeroCount++;
      } else if (strings[offset] != null && value == null) {
        nonZeroCount--;
      }
      strings[offset] = value;
    }

    void clear(int offset) {
      if (strings[offset] != null) nonZeroCount--;
      strings[offset] = null;
    }

    boolean isEmpty() {
      return nonZeroCount == 0;
    }

    int nonZeroCount() {
      return nonZeroCount;
    }

    String stringAt(int offset) {
      return strings[offset];
    }

    void copyFrom(AppContextSnapshot src) {
      System.arraycopy(src.strings, 0, strings, 0, strings.length);
      nonZeroCount = src.nonZeroCount;
    }

    void reset() {
      Arrays.fill(strings, null);
      nonZeroCount = 0;
    }
  }

  private final long queueTimeThresholdMillis;

  private final Path recordingsPath;

  private DatadogProfiler(ConfigProvider configProvider) {
    this.settings = RecordingSettings.from(configProvider);
    warnIfProfilerOptionsConfigured(log, settings.profilerOptions);
    this.profiler = DdprofLibraryLoader.javaProfiler().getComponent();
    this.taskBlockBridge =
        new TaskBlockBridge(profiler, reason -> warnTaskBlockUnsupported(log, reason));
    this.virtualParkEnabled =
        TaskBlockInstrumentationConfig.isVirtualParkEnabled(Config.get(), configProvider);
    this.detailedDebugLogging =
        configProvider.getBoolean(
            PROFILING_DETAILED_DEBUG_LOGGING, PROFILING_DETAILED_DEBUG_LOGGING_DEFAULT);
    Throwable reasonNotLoaded = DdprofLibraryLoader.javaProfiler().getReasonNotLoaded();
    if (reasonNotLoaded != null) {
      throw new UnsupportedOperationException(
          "Unable to instantiate datadog profiler", reasonNotLoaded);
    }
    if (TaskBlockInstrumentationConfig.isEnabled(Config.get(), configProvider)) {
      taskBlockBridge.reportIfUnsupported();
    }

    Set<String> contextAttributes = getContextAttributes(configProvider);
    this.orderedContextAttributes = getOrderedContextAttributes(contextAttributes, configProvider);
    this.contextSetter = new ContextSetter(profiler, orderedContextAttributes);
    // ContextSetter deduplicates and truncates to 10 internally; size arrays to its actual size.
    // size() and offsetOf are pure-Java; they are the only ContextSetter methods this bridge uses.
    int contextSize = contextSetter.size();
    boolean[] appOffsets = new boolean[contextSize];
    boolean anyApp = false;
    for (String attribute : contextAttributes) {
      int idx = contextSetter.offsetOf(attribute);
      if (idx >= 0) {
        appOffsets[idx] = true;
        anyApp = true;
      }
    }
    this.isAppOffset = appOffsets;
    this.hasAppContext = anyApp;
    this.queueTimeThresholdMillis =
        configProvider.getLong(
            PROFILING_QUEUEING_TIME_THRESHOLD_MILLIS,
            PROFILING_QUEUEING_TIME_THRESHOLD_MILLIS_DEFAULT);

    this.recordingsPath = TempLocationManager.getInstance().getTempDir().resolve("recordings");
    if (!Files.exists(recordingsPath)) {
      try {
        Files.createDirectories(
            recordingsPath,
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
      } catch (IOException e) {
        log.warn("Failed to create recordings directory: {}", recordingsPath, e);
        throw new IllegalStateException(
            "Failed to create recordings directory: " + recordingsPath, e);
      }
    }
  }

  /**
   * Computes the ordered context-attribute list (base attributes from config, then the optional
   * span-name and resource-name attributes) in the exact order used for the per-thread {@link
   * ContextSetter} and the native profiler's {@code attributes=} argument. Exposed so the OTel
   * process context can publish the same {@code attribute_key_map} before the profiler starts.
   */
  public static List<String> getOrderedContextAttributes(ConfigProvider configProvider) {
    return getOrderedContextAttributes(getContextAttributes(configProvider), configProvider);
  }

  private static List<String> getOrderedContextAttributes(
      Set<String> contextAttributes, ConfigProvider configProvider) {
    List<String> ordered = new ArrayList<>(contextAttributes);
    if (isSpanNameContextAttributeEnabled(configProvider)) {
      ordered.add(OPERATION);
    }
    if (isResourceNameContextAttributeEnabled(configProvider)) {
      ordered.add(RESOURCE);
    }
    return ordered;
  }

  void addThread() {
    profiler.addThread();
  }

  void removeThread() {
    profiler.removeThread();
  }

  public String getVersion() {
    return profiler.getVersion();
  }

  @Nullable
  public OngoingRecording start() {
    log.debug("Starting profiling");
    try {
      return new DatadogProfilerRecording(this);
    } catch (IOException | IllegalStateException e) {
      log.debug("Failed to start Datadog profiler recording", e);
      return null;
    }
  }

  @Nullable
  public RecordingData stop(OngoingRecording recording) {
    log.debug("Stopping profiling");
    return recording.stop();
  }

  /** A call-back from {@linkplain DatadogProfilerRecording#stop()} */
  void stopProfiler() {
    if (recordingFlag.compareAndSet(true, false)) {
      recordingActive = false;
      profiler.stop();
      if (isActive()) {
        log.debug("Profiling is still active. Waiting to stop.");
        while (isActive()) {
          LockSupport.parkNanos(10_000_000L);
        }
      }
    }
  }

  /**
   * @param modeOverrides the modes to switch on or off over what the configuration enables, none to
   *     check the configuration as it is
   * @return whether the given configuration, with these overrides, enables any Datadog profiler
   *     mode (cpu, wall, allocation, ...), including the modes implied by the experimental profiler
   *     options
   */
  public static boolean isAnyProfilingModeEnabled(
      ConfigProvider configProvider, Map<ProfilingMode, Boolean> modeOverrides) {
    return !RecordingSettings.of(configProvider, modeOverrides).profilingModes.isEmpty();
  }

  /** The profiling modes of the current settings, as an {@code EnumSet} copy. */
  public Set<ProfilingMode> enabledModes() {
    return EnumSet.copyOf(settings.profilingModes);
  }

  /**
   * Applies a new configuration, used by the next recording's start command, with modes switched on
   * or off over what the configuration enables, e.g. by remote config. It can only be done while no
   * recording is running, since a running recording keeps the command it was started with. The
   * context attributes and the native library can't be changed at runtime, so these keep their
   * initial configuration. See {@link RecordingSettings#from(ConfigProvider, Map)} for {@link
   * ProfilingMode#LIVEHEAP_SIZE}.
   *
   * @param configProvider the new configuration
   * @param modeOverrides the modes to switch on ({@code true}) or off ({@code false}), none to
   *     apply the configuration as it is
   * @throws IllegalStateException if a recording is running
   */
  public void reconfigure(
      ConfigProvider configProvider, Map<ProfilingMode, Boolean> modeOverrides) {
    List<String> requestedAttributes = getOrderedContextAttributes(configProvider);
    if (!requestedAttributes.equals(orderedContextAttributes)) {
      log.warn(
          "Datadog profiler context attributes can't be changed at runtime, keeping {} instead of {}",
          orderedContextAttributes,
          requestedAttributes);
    }
    RecordingSettings newSettings = RecordingSettings.of(configProvider, modeOverrides);
    final RecordingSettings previousSettings;
    synchronized (settingsLock) {
      if (recordingFlag.get()) {
        throw new IllegalStateException(
            "Datadog profiler can't be reconfigured while a recording is running");
      }
      previousSettings = settings;
      settings = newSettings;
    }
    warnIfProfilerOptionsChanged(
        log, previousSettings.profilerOptions, newSettings.profilerOptions);
    log.debug("Datadog profiler reconfigured, modes: {}", newSettings.profilingModes);
  }

  public boolean isActive() {
    try {
      String status = executeProfilerCmd("status");
      log.debug("Datadog Profiler Status = {}", status);
      return !status.contains("not active");
    } catch (IOException ignored) {
    }
    return false;
  }

  String executeProfilerCmd(String cmd) throws IOException {
    return profiler.execute(cmd);
  }

  Path newSnapshotFile() throws IOException {
    return Files.createTempFile(recordingsPath, "dd-profiler-snapshot-", ".jfr");
  }

  Path newRecording() throws IOException, IllegalStateException {
    final RecordingSettings settings;
    synchronized (settingsLock) {
      if (!recordingFlag.compareAndSet(false, true)) {
        throw new IllegalStateException("Datadog profiler session has already been started");
      }
      // reconfigure() can't replace the settings once the flag is set
      settings = this.settings;
    }
    boolean started = false;
    Path recFile = null;
    try {
      recFile = Files.createTempFile(recordingsPath, "dd-profiler-", ".jfr");
      String cmd = cmdStartProfiling(settings, orderedContextAttributes, recFile);
      String rslt = executeProfilerCmd(cmd);
      log.debug("DatadogProfiler.execute({}) = {}", cmd, rslt);
      started = true;
      recordingActive = true;
      return recFile;
    } catch (IOException | RuntimeException e) {
      if (log.isDebugEnabled()) {
        log.warn("Unable to start Datadog profiler recording", e);
      } else {
        log.warn("Unable to start Datadog profiler recording: {}", e.getMessage());
      }
      throw e;
    } finally {
      if (!started) {
        // allow a later start, possibly with another configuration, whatever the failure was
        recordingFlag.set(false);
        // don't leave an empty file behind for each failed start
        if (recFile != null) {
          try {
            Files.deleteIfExists(recFile);
          } catch (IOException ignored) {
            // best effort
          }
        }
      }
    }
  }

  void dump(Path path) {
    profiler.dump(path);
  }

  String cmdStartProfiling(Path file) throws IllegalStateException {
    return cmdStartProfiling(settings, orderedContextAttributes, file);
  }

  static String cmdStartProfiling(
      RecordingSettings settings, List<String> orderedContextAttributes, Path file)
      throws IllegalStateException {
    final ConfigProvider configProvider = settings.configProvider;
    // the derived options follow the config flags; the profiler options are merged over them
    final Set<ProfilingMode> configuredProfilingModes = settings.configuredProfilingModes;
    final String profilerOptions = settings.profilerOptions;
    // 'start' = start, 'jfr=7' = store in JFR format ready for concatenation
    StringBuilder cmd = new StringBuilder("start,jfr");
    cmd.append(",file=").append(file.toAbsolutePath());
    int derivedOptionsStart = cmd.length();
    int safemode = getSafeMode(configProvider);
    if (safemode != ProfilingConfig.PROFILING_DATADOG_PROFILER_SAFEMODE_DEFAULT) {
      // be very vocal about messing around with the profiler safemode as it may induce crashes
      log.warn(
          "Datadog profiler safemode is enabled with overridden value {}. "
              + "This is not recommended and may cause instability and crashes.",
          safemode);
    }
    cmd.append(",loglevel=").append(getLogLevel(configProvider));
    cmd.append(",jstackdepth=").append(getStackDepth(configProvider));
    cmd.append(",cstack=").append(getCStack(configProvider));
    cmd.append(",safemode=").append(getSafeMode(configProvider));
    cmd.append(",attributes=").append(String.join(";", orderedContextAttributes));
    cmd.append(",generations=").append(isTrackingGenerations(configProvider));
    if (omitLineNumbers(configProvider)) {
      cmd.append(",linenumbers=f");
    }

    // Default is true
    if (enableJMethodIDOptim(configProvider)) {
      cmd.append(",fjmethodid=false");
    }

    if (configuredProfilingModes.contains(CPU)) {
      // cpu profiling is enabled.
      String schedulingEvent = getSchedulingEvent(configProvider);
      if (schedulingEvent != null && !schedulingEvent.isEmpty()) {
        // using a user-specified event, e.g. L1-dcache-load-misses
        cmd.append(",event=").append(schedulingEvent);
        int interval = getSchedulingEventInterval(configProvider);
        if (interval > 0) {
          cmd.append(",interval=").append(interval);
        }
      } else {
        // using cpu time schedule
        int interval = getCpuInterval(configProvider);
        if (JavaVirtualMachine.isJ9())
          interval =
              interval == ProfilingConfig.PROFILING_DATADOG_PROFILER_CPU_INTERVAL_DEFAULT
                  ? ProfilingConfig.PROFILING_DATADOG_PROFILER_J9_CPU_INTERVAL_DEFAULT
                  : interval;
        cmd.append(",cpu=").append(interval).append('m');
      }
    }
    if (configuredProfilingModes.contains(WALL)) {
      // wall profiling is enabled.
      cmd.append(",wall=");
      if (getWallCollapsing(configProvider)) {
        cmd.append('~');
      }
      cmd.append(getWallInterval(configProvider)).append('m');
      // ddprof quirk: if filter parameter is omitted, it defaults to "0" (enabled),
      // not empty string (disabled). When enabled without tracing, no threads are added
      // to the filter, resulting in zero samples. We must explicitly pass filter= (empty)
      // to disable filtering and sample all threads.
      if (getWallContextFilter(configProvider)) {
        cmd.append(",filter=0");
      } else {
        cmd.append(",filter=");
      }
      cmd.append(",wallprecheck=").append(getWallPrecheck(configProvider));
    }
    cmd.append(",loglevel=").append(getLogLevel(configProvider));
    // live heap size tracking is part of live heap profiling, which it enables
    final boolean liveHeap =
        configuredProfilingModes.contains(MEMLEAK)
            || configuredProfilingModes.contains(LIVEHEAP_SIZE);
    if (configuredProfilingModes.contains(ALLOCATION) || liveHeap) {
      // allocation profiling or live heap profiling is enabled
      cmd.append(",memory=").append(getAllocationInterval(configProvider)).append('b');
      cmd.append(':');
      if (configuredProfilingModes.contains(ALLOCATION)) {
        cmd.append('a');
      }
      if (liveHeap) {
        cmd.append(configuredProfilingModes.contains(LIVEHEAP_SIZE) ? 'L' : 'l');
        cmd.append(':')
            .append(Strings.format("%.2f", getLiveHeapSamplePercent(configProvider) / 100.0d));
      }
    }
    if (configuredProfilingModes.contains(NATIVEMEM)) {
      // native memory (malloc) profiling is enabled
      cmd.append(",nativemem=").append(getNativeMemoryInterval(configProvider));
    }
    if (configuredProfilingModes.contains(NATIVESOCKET)) {
      // native socket I/O profiling is enabled
      String interval = getNativeSocketInterval(configProvider);
      cmd.append(",natsock");
      if (interval != null && !interval.isEmpty()) {
        cmd.append('=').append(interval);
      }
    }
    if (profilerOptions != null && !profilerOptions.isEmpty()) {
      String mergedOptions =
          mergeProfilerOptions(cmd.substring(derivedOptionsStart), profilerOptions);
      cmd.setLength(derivedOptionsStart);
      cmd.append(mergedOptions);
    }
    String cmdString = cmd.toString();
    log.debug("Datadog profiler command line: {}", cmdString);
    return cmdString;
  }

  static String mergeProfilerOptions(String derivedOptions, String configuredOptions) {
    Map<String, String> configuredByName = configuredProfilerOptions(configuredOptions);

    StringBuilder mergedOptions = new StringBuilder();
    for (int start = 0; start <= derivedOptions.length(); ) {
      int end = derivedOptions.indexOf(',', start);
      if (end < 0) {
        end = derivedOptions.length();
      }
      String trimmedOption = derivedOptions.substring(start, end).trim();
      if (!trimmedOption.isEmpty()
          && !overridesDerivedProfilerOption(configuredByName, profilerOptionName(trimmedOption))) {
        mergedOptions.append(',').append(trimmedOption);
      }
      if (end == derivedOptions.length()) {
        break;
      }
      start = end + 1;
    }
    for (String option : configuredByName.values()) {
      mergedOptions.append(',').append(option);
    }
    return mergedOptions.toString();
  }

  private static Map<String, String> configuredProfilerOptions(String configuredOptions) {
    Map<String, String> configuredByName = new LinkedHashMap<>();
    for (int start = 0; start <= configuredOptions.length(); ) {
      int end = configuredOptions.indexOf(',', start);
      if (end < 0) {
        end = configuredOptions.length();
      }
      String trimmedOption = configuredOptions.substring(start, end).trim();
      if (!trimmedOption.isEmpty()) {
        String name = profilerOptionName(trimmedOption);
        if (!isReservedProfilerOption(name)) {
          if (isCpuEngineOption(name)) {
            configuredByName.remove("cpu");
            configuredByName.remove("event");
          }
          // Reinsert duplicate keys to order them by their last occurrence.
          configuredByName.remove(name);
          configuredByName.put(name, normalizeProfilerOption(name, trimmedOption));
        }
      }
      if (end == configuredOptions.length()) {
        break;
      }
      start = end + 1;
    }
    return configuredByName;
  }

  private static boolean overridesDerivedProfilerOption(
      Map<String, String> configuredByName, String derivedName) {
    if (configuredByName.containsKey(derivedName)) {
      return true;
    }
    if (isCpuEngineOption(derivedName)) {
      return configuredByName.containsKey("cpu") || configuredByName.containsKey("event");
    }
    return "interval".equals(derivedName) && configuredByName.containsKey("cpu");
  }

  private static boolean isCpuEngineOption(String name) {
    return "cpu".equals(name) || "event".equals(name);
  }

  private static String normalizeProfilerOption(String name, String option) {
    int equals = option.indexOf('=');
    return equals < 0 ? name : name + '=' + option.substring(equals + 1).trim();
  }

  /** Surfaces a disabled TaskBlock bridge locally and through telemetry logs. */
  static void warnTaskBlockUnsupported(Logger logger, String reason) {
    logger.warn(SEND_TELEMETRY, reason);
  }

  /**
   * Warns about the profiler options of a new configuration unless they are the ones already warned
   * about, e.g. the local ones that each remote config change applies again.
   */
  static void warnIfProfilerOptionsChanged(
      Logger logger, String previousOptions, String configuredOptions) {
    if (!Objects.equals(previousOptions, configuredOptions)) {
      warnIfProfilerOptionsConfigured(logger, configuredOptions);
    }
  }

  static void warnIfProfilerOptionsConfigured(Logger logger, String configuredOptions) {
    if (configuredOptions != null && !configuredOptions.isEmpty()) {
      logger.warn(SEND_TELEMETRY, PROFILER_OPTIONS_WARNING);
    }
  }

  private static String profilerOptionName(String option) {
    int equals = option.indexOf('=');
    String name = equals < 0 ? option : option.substring(0, equals).trim();
    return name.toLowerCase(Locale.ROOT);
  }

  private static boolean isReservedProfilerOption(String name) {
    switch (name) {
      case "start":
      case "resume":
      case "stop":
      case "check":
      case "status":
      case "list":
      case "version":
      case "jfr":
      case "file":
      case "attributes":
        return true;
      default:
        return false;
    }
  }

  static void applyProfilerOptionModes(Set<ProfilingMode> modes, String configuredOptions) {
    if (configuredOptions == null || configuredOptions.isEmpty()) {
      return;
    }
    Map<String, String> configuredByName = configuredProfilerOptions(configuredOptions);
    if (configuredByName.containsKey("cpu") || configuredByName.containsKey("event")) {
      modes.remove(CPU);
    }
    for (Map.Entry<String, String> option : configuredByName.entrySet()) {
      String name = option.getKey();
      switch (name) {
        case "cpu":
          modes.add(CPU);
          break;
        case "event":
          String event = profilerOptionValue(option.getValue());
          if (!event.isEmpty() && !"alloc".equals(event) && !"noop".equals(event)) {
            modes.add(CPU);
          }
          break;
        case "wall":
          modes.add(WALL);
          break;
        case "memory":
          applyMemoryProfilerModes(modes, profilerOptionValue(option.getValue()));
          break;
        case "nativemem":
          modes.add(NATIVEMEM);
          break;
        case "natsock":
          modes.add(NATIVESOCKET);
          break;
        default:
          break;
      }
    }
    String generations = configuredByName.get("generations");
    if (generations != null && profilerBooleanValue(generations)) {
      modes.add(MEMLEAK);
    }
  }

  private static void applyMemoryProfilerModes(Set<ProfilingMode> modes, String value) {
    modes.remove(ALLOCATION);
    modes.remove(MEMLEAK);
    modes.remove(LIVEHEAP_SIZE);
    int separator = value.indexOf(':');
    if (separator < 0) {
      modes.add(ALLOCATION);
      modes.add(MEMLEAK);
      return;
    }
    String flags = value.substring(separator + 1);
    int nextSeparator = flags.indexOf(':');
    if (nextSeparator >= 0) {
      flags = flags.substring(0, nextSeparator);
    }
    if (flags.indexOf('a') >= 0) {
      modes.add(ALLOCATION);
    }
    if (flags.indexOf('l') >= 0 || flags.indexOf('L') >= 0) {
      modes.add(MEMLEAK);
    }
    if (flags.indexOf('L') >= 0) {
      modes.add(LIVEHEAP_SIZE);
    }
  }

  private static String profilerOptionValue(String option) {
    int equals = option.indexOf('=');
    return equals < 0 ? "" : option.substring(equals + 1).trim();
  }

  private static boolean profilerBooleanValue(String option) {
    String value = profilerOptionValue(option);
    return value.isEmpty()
        || "y".equals(value)
        || "yes".equals(value)
        || "t".equals(value)
        || "true".equals(value)
        || "1".equals(value);
  }

  public void recordTraceRoot(long rootSpanId, String endpoint, String operation) {
    if (!profiler.recordTraceRoot(rootSpanId, endpoint, operation, MAX_NUM_ENDPOINTS)) {
      log.debug(
          "Endpoint event not written because more than {} distinct endpoints have been encountered."
              + " This avoids excessive memory overhead.",
          MAX_NUM_ENDPOINTS);
    }
  }

  public int operationNameOffset() {
    return offsetOf(OPERATION);
  }

  public int resourceNameOffset() {
    return offsetOf(RESOURCE);
  }

  public int offsetOf(String attribute) {
    return contextSetter.offsetOf(attribute);
  }

  /**
   * Combined per-activation write: full trace/span context plus the span-derived operation and
   * resource attributes, in a single native call, followed by a reapply of app-managed attributes
   * (the native call resets all custom slots). A negative attribute offset (or null value) skips
   * that attribute.
   */
  public void setTraceContext(
      long rootSpanId,
      long spanId,
      long traceIdHigh,
      long traceIdLow,
      int operationOffset,
      CharSequence operationName,
      int resourceOffset,
      CharSequence resourceName) {
    if (spanId == 0) {
      // The native setTraceContext is the activation path and rejects a zero span with
      // IllegalArgumentException — which the catch below would swallow, leaving the previous
      // span's context stale on this thread. Span ids are non-zero by construction
      // (IdGenerationStrategy never returns 0; DDSpanId.ZERO means "no span"), so a zero here is
      // not expected; degrade to a clean clear rather than a silently-swallowed throw over stale
      // state.
      clearTraceContext();
      return;
    }
    debugLogging(rootSpanId);
    try {
      profiler.setTraceContext(
          rootSpanId,
          spanId,
          traceIdHigh,
          traceIdLow,
          operationOffset,
          operationName,
          resourceOffset,
          resourceName);
    } catch (Throwable e) {
      log.debug("Failed to set trace context", e);
    }
    // Skip operationOffset/resourceOffset: setTraceContext just wrote the span-derived values
    // there natively. If profiling.context.attributes also names _dd.trace.operation/resource,
    // that offset is app-owned too (see isAppOffset); reapplying it here would immediately
    // overwrite the fresh span-derived value with a stale app-recorded one.
    reapplyAppContext(operationOffset, resourceOffset);
  }

  /** Per-deactivation clear; reapplies app-managed attributes afterwards (see setTraceContext). */
  public void clearTraceContext() {
    debugLogging(0L);
    try {
      profiler.clearTraceContext();
    } catch (Throwable e) {
      log.debug("Failed to clear trace context", e);
    }
    reapplyAppContext();
  }

  public void setSpanContext(long rootSpanId, long spanId, long traceIdHigh, long traceIdLow) {
    setTraceContext(rootSpanId, spanId, traceIdHigh, traceIdLow, -1, null, -1, null);
  }

  public void clearSpanContext() {
    clearTraceContext();
  }

  boolean hasParkTaskBlockSupport() {
    return taskBlockBridge.hasParkSupport();
  }

  boolean parkEnter() {
    return recordingActive && taskBlockBridge.parkEnter();
  }

  boolean isUnparkAttributionEnabled() {
    return recordingActive && taskBlockBridge.hasParkSupport();
  }

  void parkExit(long blocker, long unblockingSpanId) {
    taskBlockBridge.parkExit(blocker, unblockingSpanId);
  }

  boolean isVirtualParkEnabled() {
    return virtualParkEnabled && recordingActive && taskBlockBridge.hasVirtualParkSupport();
  }

  boolean virtualParkExit(long elapsedNanos, long blocker, long unblockingSpanId) {
    return virtualParkEnabled
        && recordingActive
        && taskBlockBridge.virtualParkExit(elapsedNanos, blocker, unblockingSpanId);
  }

  long beginTaskBlock() {
    return recordingActive ? taskBlockBridge.beginTaskBlock() : 0L;
  }

  boolean endTaskBlock(long token, long blocker, long unblockingSpanId) {
    return token != 0L && taskBlockBridge.endTaskBlock(token, blocker, unblockingSpanId);
  }

  public boolean setContextValue(int offset, String value) {
    if (offset >= 0 && value != null) {
      try {
        // Native call first; snapshot updated only on success so Java and ddprof state stay in
        // sync.
        if (profiler.setContextValue(offset, value)) {
          recordAppContextValue(offset, value);
          return true;
        }
        // Rejected (e.g. >255-byte UTF-8, dictionary full): the native call already cleared this
        // slot. Restore it from the still-current Java snapshot so a rejected write doesn't blank
        // the attribute until the next span boundary.
        reapplyAppContext();
      } catch (Throwable e) {
        log.debug("Failed to set context value", e);
      }
    }
    return false;
  }

  public boolean setContextValue(String attribute, String value) {
    if (contextSetter != null) {
      return setContextValue(contextSetter.offsetOf(attribute), value);
    }
    return false;
  }

  public boolean clearContextValue(String attribute) {
    if (contextSetter != null) {
      return clearContextValue(contextSetter.offsetOf(attribute));
    }
    return false;
  }

  /**
   * Clears the app-managed context attribute at {@code offset} on this thread (native slot plus the
   * per-thread snapshot). The underlying native {@code clearContextValue} is best-effort and
   * returns no status. No caller currently consumes the result; it is kept for symmetry with {@link
   * #setContextValue(int, String)} and to signal an unconfigured/failed clear.
   *
   * @param offset the app-managed context-attribute slot to clear; a negative value (an
   *     unconfigured attribute) is a no-op
   * @return {@code true} if a valid, non-negative {@code offset} was cleared without error; {@code
   *     false} if {@code offset} is negative or the native clear threw
   */
  public boolean clearContextValue(int offset) {
    if (offset >= 0) {
      try {
        // Native call first; snapshot updated only after it returns so a throw leaves both sides
        // consistent.
        profiler.clearContextValue(offset);
        recordAppContextValue(offset, null);
        return true;
      } catch (Throwable t) {
        log.debug("Failed to clear context value", t);
      }
    }
    return false;
  }

  /**
   * Re-applies this thread's application-managed context attributes after a span activation or
   * deactivation. The native {@code setTraceContext}/{@code clearTraceContext} clears all custom
   * attribute slots; this restores the app-owned ones so they remain visible during the new span's
   * lifetime — or after the last span closes, since native {@code setContextValue} publishes the
   * record (valid=1) even with no active span. No-op when no application attributes are configured
   * or none have been set on this thread.
   *
   * <p>Per-slot native {@code setContextValue} calls (each resolved through the process-wide value
   * cache, so no re-encoding on a hit). A single-JNI-call batch is a possible future optimization
   * (java-profiler PROF-15361); per-slot is adequate for the typical small app-attribute count.
   */
  public void reapplyAppContext() {
    reapplyAppContext(-1, -1);
  }

  /**
   * Same as {@link #reapplyAppContext()}, but leaves {@code operationOffset}/{@code resourceOffset}
   * alone. Used by {@link #setTraceContext} to avoid clobbering the operation/resource offsets it
   * just wrote natively, in the edge case where those offsets are also app-owned (see {@link
   * #isAppOffset}). Pass -1 for either argument to skip nothing.
   */
  private void reapplyAppContext(int operationOffset, int resourceOffset) {
    if (!hasAppContext) {
      return;
    }
    AppContextSnapshot snapshot = appContextValues.get();
    if (snapshot == null) {
      return;
    }
    try {
      int remaining = snapshot.nonZeroCount();
      for (int i = 0; i < isAppOffset.length && remaining > 0; i++) {
        if (i == operationOffset || i == resourceOffset) {
          continue;
        }
        String s = snapshot.stringAt(i);
        if (s != null) {
          profiler.setContextValue(i, s);
          remaining--;
        }
      }
    } catch (Throwable e) {
      log.debug("Failed to reapply context", e);
    }
  }

  /** Clears the per-thread app-context snapshot. Used in tests and internally. */
  void clearAppContextSnapshot() {
    appContextValues.remove();
    scopeStack.remove();
  }

  /**
   * Immediately writes {@code snapshot} into the ddprof native slots for every app-context offset,
   * clearing any offset not present in the snapshot. Reads the restored state from the per-thread
   * {@code appContextValues} TL (already updated by {@link #restoreAppContext}) rather than from
   * the saved slot directly, because {@link ScopeStack#release()} resets the slot before this
   * method is called. Called by {@link DatadogProfilingScope#close} so that native state matches
   * the restored Java-side snapshot right away, without waiting for the next span activation.
   */
  void syncNativeAppContext() {
    if (!hasAppContext) {
      return;
    }
    AppContextSnapshot snapshot = appContextValues.get();
    try {
      for (int i = 0; i < isAppOffset.length; i++) {
        if (!isAppOffset[i]) {
          continue;
        }
        String value = snapshot != null ? snapshot.stringAt(i) : null;
        if (value != null) {
          profiler.setContextValue(i, value);
        } else {
          profiler.clearContextValue(i);
        }
      }
    } catch (Throwable e) {
      log.debug("Failed to sync native app context on scope close", e);
    }
  }

  /**
   * Returns a copy of the current app-context snapshot for later restoration, or {@code null} if
   * nothing is set. Called by {@link DatadogProfilingScope} on construction to implement
   * save/restore across scope boundaries.
   */
  AppContextSnapshot saveAppContext() {
    AppContextSnapshot current = appContextValues.get();
    if (current == null || current.isEmpty()) {
      return null;
    }
    ScopeStack stack = scopeStack.get();
    if (stack == null) {
      stack = new ScopeStack(isAppOffset.length);
      scopeStack.set(stack);
    }
    AppContextSnapshot slot = stack.borrow();
    slot.copyFrom(current);
    return slot;
  }

  /**
   * Restores a previously saved app-context snapshot. If {@code saved} is {@code null} the
   * ThreadLocal is removed, otherwise the current snapshot is overwritten with {@code saved}.
   * Called by {@link DatadogProfilingScope#close()}.
   */
  void restoreAppContext(AppContextSnapshot saved) {
    if (saved == null) {
      appContextValues.remove();
    } else {
      AppContextSnapshot current = appContextValues.get();
      if (current == null) {
        current = new AppContextSnapshot(isAppOffset.length);
        appContextValues.set(current);
      }
      current.copyFrom(saved);
      ScopeStack stack = scopeStack.get();
      if (stack != null) {
        stack.release();
      }
    }
  }

  private void recordAppContextValue(int offset, String value) {
    if (!hasAppContext || offset < 0 || offset >= isAppOffset.length || !isAppOffset[offset]) {
      return;
    }
    AppContextSnapshot snapshot = appContextValues.get();
    if (value == null) {
      if (snapshot == null) {
        return;
      }
      snapshot.clear(offset);
      if (snapshot.isEmpty()) {
        appContextValues.remove();
      }
      return;
    }
    if (snapshot == null) {
      snapshot = new AppContextSnapshot(isAppOffset.length);
      appContextValues.set(snapshot);
    }
    // Reapply resolves the value → encoding via the process-wide cache, so the snapshot only needs
    // the String value.
    if (!value.equals(snapshot.stringAt(offset))) {
      snapshot.record(offset, value);
    }
  }

  private void debugLogging(long localRootSpanId) {
    if (detailedDebugLogging && log.isDebugEnabled()) {
      log.debug("localRootSpanId={}", localRootSpanId, new Throwable());
    }
  }

  public int[] snapshot() {
    int n = isAppOffset.length;
    if (n == 0) {
      return EMPTY;
    }
    // Native read of the current thread's sidecar tag encodings; does not reset the record.
    int[] tags = new int[n];
    profiler.copyContextTags(tags);
    return tags;
  }

  public void recordSetting(String name, String value) {
    profiler.recordSetting(name, value);
  }

  public void recordSetting(String name, String value, String unit) {
    profiler.recordSetting(name, value, unit);
  }

  public QueueTimeTracker newQueueTimeTracker() {
    return new QueueTimeTracker(this, profiler.getCurrentTicks());
  }

  /** Whether a recording is running in the native profiler, by any instance. */
  static boolean isRecordingActive() {
    return recordingActive;
  }

  /**
   * Whether a queue time measured from {@code startMillis} is long enough to record, and there is
   * still a recording to record it to, since it may have stopped while the task was queued.
   */
  boolean shouldRecordQueueTimeEvent(long startMillis) {
    return isRecordingActive()
        && System.currentTimeMillis() - startMillis >= queueTimeThresholdMillis;
  }

  void recordQueueTimeEvent(
      long startTicks,
      Object task,
      Class<?> scheduler,
      Class<?> queueType,
      int queueLength,
      Thread origin) {
    if (profiler != null) {
      // note: because this type traversal can update secondary_super_cache (see JDK-8180450)
      // we avoid doing this unless we are absolutely certain we will record the event
      Class<?> taskType = TaskWrapper.getUnwrappedType(task);
      if (taskType != null) {
        long endTicks = profiler.getCurrentTicks();
        profiler.recordQueueTime(
            startTicks, endTicks, taskType, scheduler, queueType, queueLength, origin);
      }
    }
  }
}
