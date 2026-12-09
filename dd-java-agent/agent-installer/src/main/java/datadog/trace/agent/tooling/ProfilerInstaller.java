package datadog.trace.agent.tooling;

import com.datadog.profiling.agent.ProfilingAgent;
import datadog.trace.api.profiling.DatadogProfilerConfig;
import datadog.trace.api.profiling.JfrProfilerConfig;
import datadog.trace.api.profiling.ProfilingConfig;

public class ProfilerInstaller {
  /**
   * Starts the profiler if it is enabled.
   *
   * @param profiling the profiler settings
   * @param ddprof the Datadog profiler settings
   * @param jfr the JFR profiler settings
   * @return whether the profiler is enabled
   */
  public static boolean installProfiler(
      ProfilingConfig profiling, DatadogProfilerConfig ddprof, JfrProfilerConfig jfr) {
    if (profiling.enablement().isActive()) {
      try {
        ProfilingAgent.run(true, null, profiling, ddprof, jfr);
        return true;
      } catch (Exception e) {
        throw new RuntimeException(e);
      }
    }
    return false;
  }
}
