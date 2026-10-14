package com.datadog.profiling.agent;

import static datadog.environment.JavaVirtualMachine.isJavaVersion;
import static datadog.environment.JavaVirtualMachine.isJavaVersionAtLeast;
import static datadog.environment.JavaVirtualMachine.isOracleJDK8;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_OTLP_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_OTLP_ENABLED_DEFAULT;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_SCRUB_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_SCRUB_ENABLED_DEFAULT;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_SCRUB_FAIL_OPEN;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_SCRUB_FAIL_OPEN_DEFAULT;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_START_FORCE_FIRST;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_START_FORCE_FIRST_DEFAULT;
import static datadog.trace.api.telemetry.LogCollector.SEND_TELEMETRY;
import static datadog.trace.util.AgentThreadFactory.AGENT_THREAD_GROUP;

import com.datadog.profiling.controller.ConfigurationException;
import com.datadog.profiling.controller.ProfilerFlareReporter;
import com.datadog.profiling.controller.ProfilingSystem;
import com.datadog.profiling.controller.UnsupportedEnvironmentException;
import com.datadog.profiling.controller.jfr.JFRAccess;
import com.datadog.profiling.remoteconfig.ProfilingConfigPoller;
import com.datadog.profiling.uploader.OtlpProfileUploader;
import com.datadog.profiling.uploader.ProfileUploader;
import com.datadog.profiling.utils.Timestamper;
import datadog.communication.ddagent.SharedCommunicationObjects;
import datadog.trace.api.Config;
import datadog.trace.api.Platform;
import datadog.trace.api.config.ProfilingConfig;
import datadog.trace.api.profiling.ProfilerFlareLogger;
import datadog.trace.api.profiling.RecordingData;
import datadog.trace.api.profiling.RecordingDataListener;
import datadog.trace.api.profiling.RecordingType;
import datadog.trace.bootstrap.config.provider.ConfigProvider;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Profiling agent implementation */
public class ProfilingAgent {

  private static final Logger log = LoggerFactory.getLogger(ProfilingAgent.class);

  private static final Predicate<String> API_KEY_REGEX =
      Pattern.compile("^[0-9a-fA-F]{32}$").asPredicate();

  private static volatile ProfilingSystem profiler;
  private static volatile ProfileUploader uploader;
  private static volatile ProfilingRemoteConfigHandler remoteConfigHandler;
  private static volatile OtlpProfileUploader otlpUploader;

  private static class DataDumper implements RecordingDataListener {
    private final Path path;

    DataDumper(Path path) {
      if (Files.notExists(path)) {
        try {
          Files.createDirectories(path);
        } catch (IOException e) {
          log.warn("Unable to crate the debug profile dump directory", e);
          this.path = null;
          return;
        }
      }
      if (!Files.isDirectory(path)) {
        log.warn("Profiler debug dump path must be an existing directory");
        this.path = null;
      } else {
        this.path = path;
      }
    }

    @Override
    public void onNewData(RecordingType type, RecordingData data, boolean handleSynchronously) {
      if (path == null) {
        return;
      }
      try {
        Path tmp = Files.createTempFile(path, "dd-profiler-debug-", ".jfr");
        Files.copy(data.getStream(), tmp, StandardCopyOption.REPLACE_EXISTING);
        log.debug("Debug profile stored as {}", tmp);
      } catch (IOException e) {
        log.debug("Unable to write debug profile dump", e);
      }
    }
  }

  /**
   * Main entry point into profiling Note: this must be reentrant because we may want to start
   * profiling before any other tool, and then attempt to start it again at normal time
   */
  @SuppressFBWarnings(
      value = "USO_UNSAFE_STATIC_METHOD_SYNCHRONIZATION",
      justification =
          "Agent-internal class; Class object does not escape to app code and lock only guards reentrant one-time profiler startup.")
  public static synchronized boolean run(final boolean earlyStart, Instrumentation inst)
      throws IllegalArgumentException, IOException {
    if (profiler == null) {
      final Config config = Config.get();
      final ConfigProvider configProvider = ConfigProvider.getInstance();

      // Register the profiler flare before we start the profiling system, but early during the
      // profiler lifecycle
      ProfilerFlareReporter.register();
      ProcessContext.register(configProvider);

      boolean startForceFirst =
          Platform.isNativeImage()
              || configProvider.getBoolean(
                  PROFILING_START_FORCE_FIRST, PROFILING_START_FORCE_FIRST_DEFAULT);

      if (!isStartForceFirstSafe()) {
        log.debug(
            "Starting profiling in premain can lead to crashes in this JDK. Delaying the startup.");
        startForceFirst = false;
      }

      if (earlyStart && !startForceFirst) {
        log.debug("Profiling: not starting first");
        // early startup is disabled;
        return true;
      }
      if (!config.isProfilingEnabled()) {
        log.debug(SEND_TELEMETRY, "Profiling: disabled");
        return false;
      }
      if (config.getApiKey() != null && !API_KEY_REGEX.test(config.getApiKey())) {
        log.info(
            "Profiling: API key doesn't match expected format, expected to get a 32 character hex string. Profiling is disabled.");
        return false;
      }

      try {
        JFRAccess.setup(inst);
        Timestamper.override(JFRAccess.instance());

        String dumpPath = configProvider.getString(ProfilingConfig.PROFILING_DEBUG_DUMP_PATH);
        // local: only the listener chain below consumes the dumper
        DataDumper dumper = dumpPath != null ? new DataDumper(Paths.get(dumpPath)) : null;

        uploader = new ProfileUploader(config, configProvider);

        if (configProvider.getBoolean(PROFILING_OTLP_ENABLED, PROFILING_OTLP_ENABLED_DEFAULT)) {
          otlpUploader = new OtlpProfileUploader(config, configProvider);
        }

        RecordingDataListener listener = uploader::upload;
        if (dumper != null) {
          RecordingDataListener upload = listener;
          listener =
              (type, data, sync) -> {
                dumper.onNewData(type, data, sync);
                upload.onNewData(type, data, sync);
              };
        }
        if (otlpUploader != null) {
          OtlpProfileUploader otlp = otlpUploader;
          listener =
              withOtlpUpload(listener, (type, data, sync) -> otlp.upload(type, data, sync, null));
        }
        // the scrubber must wrap the OTLP listener so OTLP receives the scrubbed copy, not the
        // raw recording; it also wraps the combined dumper+uploader so debug dumps stay scrubbed
        // Oracle JDK 8 JFR format has quirks that make scrubbing unreliable — skip it to avoid
        // corrupting customer data
        if (configProvider.getBoolean(PROFILING_SCRUB_ENABLED, PROFILING_SCRUB_ENABLED_DEFAULT)
            && !isOracleJDK8()) {
          List<String> excludeEventTypes =
              configProvider.getList(ProfilingConfig.PROFILING_SCRUB_EXCLUDE_EVENTS);
          boolean failOpen =
              configProvider.getBoolean(
                  PROFILING_SCRUB_FAIL_OPEN, PROFILING_SCRUB_FAIL_OPEN_DEFAULT);
          listener = wrapWithScrubber(listener, excludeEventTypes, failOpen);
        }

        final Duration startupDelay = Duration.ofSeconds(config.getProfilingStartDelay());
        final Duration uploadPeriod = Duration.ofSeconds(config.getProfilingUploadPeriod());

        // Randomize startup delay for up to one upload period. Consider having separate setting for
        // this in the future
        final Duration startupDelayRandomRange = uploadPeriod;

        final ProfilingSystem system =
            new ProfilingSystem(
                configProvider,
                context -> CompositeController.build(configProvider, context),
                listener,
                startupDelay,
                startupDelayRandomRange,
                uploadPeriod,
                startForceFirst);
        system.init();
        profiler = system;
        if (ProfilingConfigPoller.isEnabled(config)) {
          // initialized, but recording only starts when requested by remote config
          log.debug("Profiling lifecycle: initialized -> idle (enablement 'ready')");
          if (config.isTelemetryEnabled()) {
            // the application starts with the profiler (enablement 'ready') reported disabled
            system.reportProfilerChangesToTelemetry();
          }
          connectRemoteConfigToProfiler();
        } else {
          system.start();
          log.debug("Profiling has started");
        }

        try {
          /*
          Note: shutdown hooks are tricky because JVM holds reference for them forever preventing
          GC for anything that is reachable from it.
          This means that if/when we implement functionality to manually shutdown profiler we would
          need to not forget to add code that removes this shutdown hook from JVM.
           */
          Runtime.getRuntime().addShutdownHook(new ShutdownHook(profiler, uploader, otlpUploader));
        } catch (final IllegalStateException ex) {
          // The JVM is already shutting down.
        }
      } catch (final UnsupportedEnvironmentException | ConfigurationException e) {
        ProfilerFlareLogger.getInstance().log("Failed to initialize profiling agent!", e);
        ProfilerFlareReporter.reportInitializationException(e);
        if (profiler == null && uploader != null) {
          uploader.shutdown();
          uploader = null;
        }
      }
    }
    return false;
  }

  /**
   * Subscribes to profiling remote config. Called reflectively by {@code
   * datadog.trace.bootstrap.Agent} once the shared communication objects exist. This subscribes
   * immediately so that APM_PROFILING is included in the first remote config poll request; configs
   * received before the profiler is initialized are kept, and applied once it is.
   */
  public static void startRemoteConfig(SharedCommunicationObjects sco) {
    Config config = Config.get();
    // checked before taking the lock, which the profiler initialization holds
    if (!ProfilingConfigPoller.isEnabled(config)) {
      log.debug("Profiling remote config is only enabled with profiling enablement 'ready'");
      return;
    }
    subscribeToRemoteConfig(config, sco);
  }

  private static synchronized void subscribeToRemoteConfig(
      Config config, SharedCommunicationObjects sco) {
    if (remoteConfigHandler != null) {
      return; // already subscribed
    }
    // Subscribe immediately so APM_PROFILING is included in the first poll request.
    // The handler keeps the latest configs until the profiler becomes available.
    // The profiler can be started by remote config as soon as the handler is connected to it,
    // which can be in premain: it only starts once the startup delay is over, unless forced to
    // start first.
    ProfilingRemoteConfigHandler handler =
        new ProfilingRemoteConfigHandler(ConfigProvider.getInstance(), isStartForceFirstSafe());
    ProfilingConfigPoller poller = new ProfilingConfigPoller(handler);
    if (!poller.start(config, sco)) {
      // nothing will ever ask the profiler to start
      log.warn(
          "Profiling enablement is 'ready', but remote config is not enabled: the profiler will not start");
      return;
    }
    remoteConfigHandler = handler;
    // configs received until then are kept by the handler, and applied once it is connected
    connectRemoteConfigToProfiler();
  }

  /**
   * Connects the profiler to the remote config handler, if there is one, so that later configs are
   * applied. Called with the class lock held once the profiling system is initialized.
   */
  private static void connectRemoteConfigToProfiler() {
    ProfilingRemoteConfigHandler handler = remoteConfigHandler;
    if (profiler != null && handler != null) {
      handler.setProfilingSystem(profiler);
    }
  }

  /**
   * Runs {@code downstream} first and then {@code otlp}, so OTLP export never delays the classic
   * upload. The OTLP reference is taken before downstream runs, since downstream may release the
   * base reference and free the recording; {@code otlp} must release that reference. If the
   * reference cannot be taken, only {@code downstream} runs.
   */
  static RecordingDataListener withOtlpUpload(
      RecordingDataListener downstream, RecordingDataListener otlp) {
    return (type, data, sync) -> {
      boolean retained = false;
      try {
        data.retain();
        retained = true;
      } catch (IllegalStateException e) {
        log.warn(SEND_TELEMETRY, "OTLP upload skipped, JFR upload will continue", e);
      }
      try {
        downstream.onNewData(type, data, sync);
      } finally {
        if (retained) {
          otlp.onNewData(type, data, sync);
        }
      }
    };
  }

  private static RecordingDataListener wrapWithScrubber(
      RecordingDataListener listener, List<String> excludeEventTypes, boolean failOpen) {
    try {
      return ScrubRecordingDataListener.wrap(listener, excludeEventTypes, failOpen);
    } catch (Exception e) {
      log.warn(SEND_TELEMETRY, "Failed to initialize JFR scrubber", e);
      return listener;
    }
  }

  private static boolean isStartForceFirstSafe() {
    return isJavaVersionAtLeast(14)
        || (isJavaVersion(13) && isJavaVersionAtLeast(13, 0, 4))
        || (isJavaVersion(11) && isJavaVersionAtLeast(11, 0, 8));
  }

  public static void shutdown() {
    shutdown(profiler, uploader, otlpUploader, false);
  }

  public static void shutdown(boolean snapshot) {
    shutdown(profiler, uploader, otlpUploader, snapshot);
  }

  private static final AtomicBoolean shutDownFlag = new AtomicBoolean();

  private static void shutdown(
      ProfilingSystem profiler,
      ProfileUploader uploader,
      OtlpProfileUploader otlpUploader,
      boolean snapshot) {
    if (shutDownFlag.compareAndSet(false, true)) {
      // a remote config update still in flight must not restart the profiler after it stopped.
      // Don't unsubscribe from the poller: that waits for its monitor, which it holds while a
      // config is applied, e.g. during the final upload of a stop, and would hold up JVM shutdown.
      ProfilingRemoteConfigHandler rcHandler = remoteConfigHandler;
      if (rcHandler != null) {
        rcHandler.close();
      }

      if (profiler != null) {
        profiler.shutdown(snapshot);
      }

      if (uploader != null) {
        uploader.shutdown();
      }

      if (otlpUploader != null) {
        otlpUploader.shutdown();
      }
    }
  }

  private static class ShutdownHook extends Thread {

    private final WeakReference<ProfilingSystem> profilerRef;
    private final WeakReference<ProfileUploader> uploaderRef;
    private final WeakReference<OtlpProfileUploader> otlpUploaderRef;

    private ShutdownHook(
        final ProfilingSystem profiler,
        final ProfileUploader uploader,
        final OtlpProfileUploader otlpUploader) {
      super(AGENT_THREAD_GROUP, "dd-profiler-shutdown-hook");
      profilerRef = new WeakReference<>(profiler);
      uploaderRef = new WeakReference<>(uploader);
      otlpUploaderRef = new WeakReference<>(otlpUploader);
    }

    @Override
    public void run() {
      shutdown(profilerRef.get(), uploaderRef.get(), otlpUploaderRef.get(), false);
    }
  }
}
