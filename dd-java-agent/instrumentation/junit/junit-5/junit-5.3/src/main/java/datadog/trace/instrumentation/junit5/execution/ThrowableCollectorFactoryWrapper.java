package datadog.trace.instrumentation.junit5.execution;

import datadog.trace.api.civisibility.execution.TestExecutionPolicy;
import datadog.trace.instrumentation.junit5.JUnitPlatformUtils;
import java.util.concurrent.TimeUnit;
import org.junit.platform.engine.support.hierarchical.ThrowableCollector;

public class ThrowableCollectorFactoryWrapper implements ThrowableCollector.Factory {

  private final ThrowableCollector.Factory delegate;
  private final ThreadLocal<Boolean> suppressFailures = ThreadLocal.withInitial(() -> false);
  private final ThreadLocal<TestExecutionPolicy> executionPolicy = new ThreadLocal<>();
  private final ThreadLocal<Long> executionStartNanos = new ThreadLocal<>();
  private final ThreadLocal<ThrowableCollector> collector = new ThreadLocal<>();

  public ThrowableCollectorFactoryWrapper(ThrowableCollector.Factory delegate) {
    this.delegate = delegate;
  }

  public void setSuppressFailures(boolean suppressFailures) {
    this.executionPolicy.remove();
    this.executionStartNanos.remove();
    this.suppressFailures.set(suppressFailures);
  }

  public void setExecutionPolicy(TestExecutionPolicy executionPolicy) {
    this.suppressFailures.set(false);
    this.executionPolicy.set(executionPolicy);
    this.executionStartNanos.set(System.nanoTime());
  }

  public ThrowableCollector getCollector() {
    return collector.get();
  }

  public void clearCollector() {
    collector.remove();
  }

  @Override
  public ThrowableCollector create() {
    /*
     * If failure suppression is enabled, treat non-assumption exceptions as assumption errors
     * when the policy suppresses failures, so that when asked for test execution status,
     * "aborted" is returned instead of "failed".
     * This is needed to avoid failing the build,
     * since the build will fail as long as there are failed tests.
     */
    ThrowableCollector throwableCollector;
    TestExecutionPolicy policy = executionPolicy.get();
    if (policy != null) {
      Long startNanosBoxed = executionStartNanos.get();
      long startNanos = startNanosBoxed != null ? startNanosBoxed : System.nanoTime();
      boolean[] decided = new boolean[2]; // [0] = decided, [1] = suppressed
      throwableCollector =
          new ThrowableCollector(t -> {
            if (JUnitPlatformUtils.isAssumptionFailure(t)) {
              return true;
            }
            if (!decided[0]) {
              long durationMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
              decided[1] = policy.suppressFailures(durationMillis);
              decided[0] = true;
            }
            return decided[1];
          });
    } else if (suppressFailures.get()) {
      throwableCollector = new ThrowableCollector(t -> true);
    } else {
      throwableCollector = delegate.create();
    }
    collector.set(throwableCollector);
    return throwableCollector;
  }
}
