package datadog.trace.agent.tooling.nativeimage;

import static datadog.trace.api.profiling.DatadogProfilerConfig.DATADOG_PROFILER_CONFIG_DESC;
import static datadog.trace.api.profiling.JfrProfilerConfig.JFR_PROFILER_CONFIG_DESC;
import static datadog.trace.api.profiling.ProfilingConfig.PROFILING_CONFIG_DESC;
import static datadog.trace.api.remoteconfig.RemoteConfigConfig.REMOTE_CONFIG_CONFIG_DESC;

import com.datadog.profiling.controller.openjdk.JFREventContextIntegration;
import datadog.communication.ddagent.SharedCommunicationObjects;
import datadog.metrics.api.statsd.StatsDClientManager;
import datadog.metrics.impl.statsd.DDAgentStatsDClientManager;
import datadog.trace.agent.jmxfetch.JMXFetch;
import datadog.trace.agent.tooling.MeterInstaller;
import datadog.trace.agent.tooling.ProfilerInstaller;
import datadog.trace.agent.tooling.TracerInstaller;
import datadog.trace.api.GlobalConfig;
import datadog.trace.api.profiling.ProfilingConfig;
import datadog.trace.bootstrap.ObjectStoreCleaner;
import datadog.trace.bootstrap.instrumentation.api.ProfilingContextIntegration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Activates the tracer in native executables, see {@code VMRuntimeInstrumentation}. */
public final class TracerActivation {
  private static final Logger log = LoggerFactory.getLogger(TracerActivation.class);

  public static void activate() {
    try {
      ObjectStoreCleaner.schedule();
      // Initialize meter
      MeterInstaller.installMeter();
      // Initialize tracer
      ProfilingConfig profiling = GlobalConfig.load(PROFILING_CONFIG_DESC);
      boolean withProfiler =
          ProfilerInstaller.installProfiler(
              profiling,
              GlobalConfig.load(DATADOG_PROFILER_CONFIG_DESC),
              GlobalConfig.load(JFR_PROFILER_CONFIG_DESC));
      TracerInstaller.installGlobalTracer(
          new SharedCommunicationObjects(false, GlobalConfig.load(REMOTE_CONFIG_CONFIG_DESC)),
          withProfiler
              ? new JFREventContextIntegration(profiling)
              : ProfilingContextIntegration.NoOp.INSTANCE);
      // Initialize JMXFetch
      StatsDClientManager statsDClientManager = DDAgentStatsDClientManager.statsDClientManager();
      JMXFetch.run(statsDClientManager);
    } catch (Throwable e) {
      log.warn("Problem activating datadog tracer", e);
    }
  }
}
