package datadog.trace.bootstrap.instrumentation.jfr.directallocation;

import datadog.trace.api.Config;

public class DirectAllocationProfiling {

  // Created on first use rather than at class initialization, which a native image can run at
  // build time, before the runtime settings are known
  private static volatile DirectAllocationProfiling instance;

  /**
   * Get a pre-configured shared instance.
   *
   * @return the shared instance
   */
  public static DirectAllocationProfiling getInstance() {
    DirectAllocationProfiling profiling = instance;
    if (profiling == null) {
      synchronized (DirectAllocationProfiling.class) {
        profiling = instance;
        if (profiling == null) {
          profiling = new DirectAllocationProfiling(Config.get());
          instance = profiling;
        }
      }
    }
    return profiling;
  }

  private final DirectAllocationSampler sampler;
  private final AllocatorHistogram histogram;
  private final StackWalker stackWalker;

  DirectAllocationProfiling(DirectAllocationSampler sampler, AllocatorHistogram histogram) {
    this.sampler = sampler;
    this.histogram = histogram;
    this.stackWalker = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);
  }

  private DirectAllocationProfiling(Config config) {
    this(new DirectAllocationSampler(config), new AllocatorHistogram());
  }

  public StackWalker getStackWalker() {
    return stackWalker;
  }

  public DirectAllocationSampleEvent sample(
      DirectAllocationSource source, Class<?> caller, long bytes) {
    boolean firstHit = histogram.record(caller, source, bytes);
    if (sampler.sample() || firstHit) {
      return new DirectAllocationSampleEvent(caller.getName(), source.name(), bytes);
    }
    return null;
  }
}
