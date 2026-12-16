package datadog.trace.agent.tooling.nativeimage;

import com.datadog.profiling.controller.openjdk.JFREventContextIntegration;
import datadog.communication.ddagent.SharedCommunicationObjects;
import datadog.metrics.api.statsd.StatsDClientManager;
import datadog.metrics.impl.statsd.DDAgentStatsDClientManager;
import datadog.trace.agent.jmxfetch.JMXFetch;
import datadog.trace.agent.tooling.MeterInstaller;
import datadog.trace.agent.tooling.ProfilerInstaller;
import datadog.trace.agent.tooling.TracerInstaller;
import datadog.trace.bootstrap.ObjectStoreCleaner;
import datadog.trace.bootstrap.instrumentation.api.ProfilingContextIntegration;
import datadog.trace.core.scopemanager.ContextManagerInstaller;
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
      boolean withProfiler = ProfilerInstaller.installProfiler();
      ProfilingContextIntegration integration =
          withProfiler
              ? new JFREventContextIntegration()
              : ProfilingContextIntegration.NoOp.INSTANCE;
      ContextManagerInstaller.install(integration);
      TracerInstaller.installGlobalTracer(new SharedCommunicationObjects(), integration);
      // Initialize JMXFetch
      StatsDClientManager statsDClientManager = DDAgentStatsDClientManager.statsDClientManager();
      JMXFetch.run(statsDClientManager);
    } catch (Throwable e) {
      log.warn("Problem activating datadog tracer", e);
    }
  }
}
