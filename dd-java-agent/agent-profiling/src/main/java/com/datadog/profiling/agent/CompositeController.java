package com.datadog.profiling.agent;

import static datadog.environment.OperatingSystem.isLinux;
import static datadog.environment.OperatingSystem.isMacOs;
import static datadog.trace.api.telemetry.LogCollector.SEND_TELEMETRY;

import com.datadog.profiling.controller.Controller;
import com.datadog.profiling.controller.ControllerContext;
import com.datadog.profiling.controller.OngoingRecording;
import com.datadog.profiling.controller.UnsupportedEnvironmentException;
import com.datadog.profiling.controller.ddprof.DatadogProfilerController;
import com.datadog.profiling.controller.openjdk.OpenJdkController;
import com.datadog.profiling.controller.oracle.OracleJdkController;
import com.datadog.profiling.utils.ProfilingMode;
import datadog.environment.JavaVirtualMachine;
import datadog.environment.OperatingSystem;
import datadog.environment.SystemProperties;
import datadog.trace.api.Config;
import datadog.trace.api.Platform;
import datadog.trace.api.internal.VisibleForTesting;
import datadog.trace.api.profiling.DatadogProfilerConfig;
import datadog.trace.api.profiling.DatadogProfilerEnvironment;
import datadog.trace.api.profiling.JfrProfilerConfig;
import datadog.trace.api.profiling.ProfilerFlareLogger;
import datadog.trace.api.profiling.ProfilingConfig;
import datadog.trace.api.profiling.ProfilingSnapshot;
import datadog.trace.api.profiling.RecordingData;
import datadog.trace.api.profiling.RecordingInputStream;
import datadog.trace.bootstrap.config.provider.ConfigProvider;
import de.thetaphi.forbiddenapis.SuppressForbidden;
import java.io.IOException;
import java.io.SequenceInputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import javax.annotation.Nonnull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * This class composes one or more controllers (i.e. profilers), synchronizing their recordings and
 * concatenating their outputs.
 */
public class CompositeController implements Controller {

  private static final Logger log = LoggerFactory.getLogger(CompositeController.class);

  private final List<Controller> controllers;

  public CompositeController(List<Controller> controllers) {
    assert !controllers.isEmpty() : "no controllers created";
    this.controllers = controllers;
  }

  @VisibleForTesting
  public List<Controller> getControllers() {
    return Collections.unmodifiableList(controllers);
  }

  /**
   * Starts a recording with each controller. If one of them fails to, the recordings that the
   * previous ones already started are closed before the failure is thrown: the caller gets no
   * recording to stop, so they would otherwise keep running, e.g. a JFR recording when the Datadog
   * profiler fails to start, and a retry would start another one.
   */
  @Nonnull
  @Override
  public OngoingRecording createRecording(
      @Nonnull String recordingName, ControllerContext.Snapshot context)
      throws UnsupportedEnvironmentException {
    List<OngoingRecording> recordings = new ArrayList<>(controllers.size());
    try {
      for (Controller controller : controllers) {
        recordings.add(controller.createRecording(recordingName, context));
      }
    } catch (Throwable failure) {
      try {
        // closes every started recording, even when closing one of them fails
        new CompositeOngoingRecording(recordings).close();
      } catch (RuntimeException closeFailure) {
        failure.addSuppressed(closeFailure);
      }
      throw failure;
    }
    return new CompositeOngoingRecording(recordings);
  }

  @Override
  public void configure(ControllerContext context) {
    controllers.forEach(controller -> controller.configure(context));
  }

  @Override
  public void reconfigure(
      ConfigProvider configProvider, Map<ProfilingMode, Boolean> modeOverrides) {
    controllers.forEach(controller -> controller.reconfigure(configProvider, modeOverrides));
  }

  private static class CompositeOngoingRecording implements OngoingRecording {

    private final List<OngoingRecording> recordings;

    private CompositeOngoingRecording(List<OngoingRecording> recordings) {
      this.recordings = recordings;
    }

    @Nonnull
    @Override
    public RecordingData stop() {
      // every recording must be stopped, even when another one fails to: a ddprof recording that
      // stays running would keep the profiler from starting again
      List<RecordingData> data = new ArrayList<>(recordings.size());
      RuntimeException failure = null;
      for (OngoingRecording recording : recordings) {
        try {
          data.add(recording.stop());
        } catch (RuntimeException e) {
          if (failure == null) {
            failure = e;
          } else {
            failure.addSuppressed(e);
          }
        }
      }
      if (failure != null) {
        data.forEach(RecordingData::release);
        throw failure;
      }
      return new CompositeRecordingData(data);
    }

    @Nonnull
    @Override
    public RecordingData snapshot(@Nonnull Instant start, ProfilingSnapshot.Kind kind) {
      return compose(recording -> recording.snapshot(start, kind));
    }

    @Override
    public void close() {
      // like stop(), every recording must be closed, even when another one fails to
      RuntimeException failure = null;
      for (OngoingRecording recording : recordings) {
        try {
          recording.close();
        } catch (RuntimeException e) {
          if (failure == null) {
            failure = e;
          } else {
            failure.addSuppressed(e);
          }
        }
      }
      if (failure != null) {
        throw failure;
      }
    }

    private RecordingData compose(Function<OngoingRecording, RecordingData> recorder) {
      return new CompositeRecordingData(
          recordings.stream().map(recorder).collect(Collectors.toList()));
    }
  }

  private static class CompositeRecordingData extends RecordingData {
    private final List<RecordingData> data;

    public CompositeRecordingData(List<RecordingData> data) {
      super(first(data).getStart(), first(data).getEnd(), first(data).getKind());
      this.data = data;
    }

    @Nonnull
    @Override
    public RecordingInputStream getStream() throws IOException {
      List<RecordingInputStream> streams = new ArrayList<>(data.size());
      for (RecordingData item : data) {
        streams.add(item.getStream());
      }
      return new RecordingInputStream(new SequenceInputStream(Collections.enumeration(streams)));
    }

    @Override
    public void release() {
      for (RecordingData data : data) {
        data.release();
      }
    }

    @Nonnull
    @Override
    public String getName() {
      return first(data).getName();
    }

    private static <T> T first(List<T> list) {
      return list.get(0);
    }
  }

  /**
   * Selects which profiler implementations are relevant for the given environment.
   *
   * @param profiling the profiler settings
   * @param ddprof the Datadog profiler settings
   * @param jfr the JFR profiler settings
   * @param provider the provider of the settings that are not in config groups yet
   * @param context the context shared by the controllers
   * @return a controller
   */
  @SuppressForbidden
  public static Controller build(
      ProfilingConfig profiling,
      DatadogProfilerConfig ddprof,
      JfrProfilerConfig jfr,
      ConfigProvider provider,
      ControllerContext context)
      throws UnsupportedEnvironmentException {
    List<Controller> controllers = new ArrayList<>();
    boolean isOracleJDK8 = JavaVirtualMachine.isOracleJDK8();
    boolean isDatadogProfilerEnabled = Config.get().isDatadogProfilerEnabled();
    boolean isJfrEnabled = !jfr.disabled();
    if (!isJfrEnabled) {
      log.warn(SEND_TELEMETRY, "JFR is disabled by configuration");
    } else {
      if (isOracleJDK8 && !isDatadogProfilerEnabled) {
        try {
          Class.forName("com.oracle.jrockit.jfr.Producer");
          controllers.add(OracleJdkController.instance(profiling));
        } catch (Throwable t) {
          ProfilerFlareLogger.getInstance().log("Failed to load oracle profiler", t);
        }
      }
      if (!isOracleJDK8) {
        try {
          if (Platform.hasJfr()) {
            controllers.add(OpenJdkController.instance(profiling, ddprof, jfr, provider));
          } else {
            ProfilerFlareLogger.getInstance()
                .log(
                    "JFR is not available on this platform: {}, {}",
                    OperatingSystem.type(),
                    OperatingSystem.architecture());
          }
        } catch (Throwable t) {
          ProfilerFlareLogger.getInstance().log("Failed to load openjdk profiler", t);
        }
      }
    }
    // Datadog profiler is not supported in native-image mode or on Windows, so don't try to
    // instantiate it
    if ((isLinux() || isMacOs())
        && isDatadogProfilerEnabled
        && !(Platform.isNativeImageBuilder() || Platform.isNativeImage())) {
      try {
        controllers.add(DatadogProfilerController.instance(profiling, ddprof, provider));
      } catch (Throwable error) {
        Throwable rootCause = error.getCause() == null ? error : error.getCause();
        context.setDatadogProfilerUnavailableReason(rootCause.getMessage());
        if (!isLinux()) {
          ProfilerFlareLogger.getInstance()
              .log("Datadog profiler only supported on Linux", rootCause);
        } else {
          ProfilerFlareLogger.getInstance()
              .log(
                  "Failed to instantiate Datadog profiler on {} {}",
                  OperatingSystem.type(),
                  OperatingSystem.architecture(),
                  rootCause);
        }
      }
    } else {
      if (!(isLinux() || isMacOs())) {
        context.setDatadogProfilerUnavailableReason("unavailable on OS");
      } else if (Platform.isNativeImageBuilder() || Platform.isNativeImage()) {
        context.setDatadogProfilerUnavailableReason("unavailable on GraalVM");
      } else if (!isDatadogProfilerEnabled) {
        if (!DatadogProfilerEnvironment.isSafe()) {
          context.setDatadogProfilerUnavailableReason("not safe in current environment");
        } else {
          context.setDatadogProfilerUnavailableReason("disabled");
        }
      }
    }
    controllers.forEach(controller -> controller.configure(context));
    if (controllers.isEmpty()) {
      throw new UnsupportedEnvironmentException(
          getFixProposalMessage(isDatadogProfilerEnabled, isJfrEnabled));
    } else if (controllers.size() == 1) {
      return controllers.get(0);
    }
    return new CompositeController(controllers);
  }

  private static String getFixProposalMessage(boolean datadogProfilerEnabled, boolean jfrEnabled) {
    if (!datadogProfilerEnabled && !jfrEnabled) {
      return "Profiling is disabled by configuration. Please, make sure that your configuration is correct.";
    }
    final String javaVendor = SystemProperties.getOrDefault("java.vendor", "unknown");
    final String javaVersion = SystemProperties.getOrDefault("java.version", "unknown");
    final String javaRuntimeName = SystemProperties.getOrDefault("java.runtime.name", "unknown");
    final String message =
        "Not enabling profiling for vendor="
            + javaVendor
            + ", version="
            + javaVersion
            + ", runtimeName="
            + javaRuntimeName;
    try {
      if (javaVersion == null) {
        return message;
      }
      if (javaVersion.startsWith("1.8")) {
        if (javaVendor.startsWith("Azul Systems")) {
          return message + "; it requires Zulu Java 8 (1.8.0_212+).";
        }
        if (javaVendor.startsWith("Oracle")) {
          if (javaRuntimeName.startsWith("OpenJDK")) {
            // this is a upstream build from openjdk docker repository for example
            return message + "; it requires 1.8.0_272+ OpenJDK builds (upstream)";
          } else {
            // this is a proprietary Oracle JRE/JDK 8
            return message + "; it requires Oracle JRE/JDK 8u40+";
          }
        }
        if (javaRuntimeName.startsWith("OpenJDK")) {
          return message
              + "; it requires 1.8.0_272+ OpenJDK builds from the following vendors: AdoptOpenJDK, Eclipse Temurin, Amazon Corretto, Azul Zulu, BellSoft Liberica.";
        }
      }
      return message + "; it requires OpenJDK 11+, Oracle Java 11+, or Zulu Java 8 (1.8.0_212+).";
    } catch (final Exception ex) {
      return message;
    }
  }
}
