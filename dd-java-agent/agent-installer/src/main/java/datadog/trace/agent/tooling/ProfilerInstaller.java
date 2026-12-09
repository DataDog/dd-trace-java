package datadog.trace.agent.tooling;

import com.datadog.profiling.agent.ProfilingAgent;
import datadog.trace.api.profiling.ProfilingConfig;

public class ProfilerInstaller {
  /**
   * Starts the profiler if it is enabled.
   *
   * @param profiling the profiler settings
   * @return whether the profiler is enabled
   */
  public static boolean installProfiler(ProfilingConfig profiling) {
    if (profiling.enablement().isActive()) {
      try {
        ProfilingAgent.run(true, null, profiling);
        return true;
      } catch (Exception e) {
        throw new RuntimeException(e);
      }
    }
    return false;
  }
}
