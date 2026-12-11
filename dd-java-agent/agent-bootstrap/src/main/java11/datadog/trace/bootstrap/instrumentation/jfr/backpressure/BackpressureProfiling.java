package datadog.trace.bootstrap.instrumentation.jfr.backpressure;

import datadog.trace.api.Config;
import datadog.trace.bootstrap.instrumentation.api.TaskWrapper;

public final class BackpressureProfiling {

  // Created on first use rather than at class initialization, which a native image can run at
  // build time, before the runtime settings are known
  private static volatile BackpressureProfiling instance;

  public static BackpressureProfiling getInstance() {
    BackpressureProfiling profiling = instance;
    if (profiling == null) {
      synchronized (BackpressureProfiling.class) {
        profiling = instance;
        if (profiling == null) {
          profiling = new BackpressureProfiling(Config.get());
          instance = profiling;
        }
      }
    }
    return profiling;
  }

  private final BackpressureSampler sampler;

  private BackpressureProfiling(final Config config) {
    this(new BackpressureSampler(config));
  }

  BackpressureProfiling(BackpressureSampler sampler) {
    this.sampler = sampler;
  }

  public void start() {
    sampler.start();
  }

  public void process(Class<?> backpressureMechanism, Object task) {
    if (sampler.sample()) {
      new BackpressureSampleEvent(backpressureMechanism, TaskWrapper.getUnwrappedType(task))
          .commit();
    }
  }
}
