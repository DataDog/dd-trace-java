package datadog.trace.instrumentation.junit5.execution;

import datadog.trace.api.civisibility.execution.TestExecutionPolicy;
import datadog.trace.instrumentation.junit5.JUnitPlatformUtils;
import datadog.trace.instrumentation.junit5.TestEventsHandlerHolder;
import datadog.trace.util.MethodHandles;
import java.lang.invoke.MethodHandle;
import java.util.function.Predicate;
import org.junit.platform.engine.support.hierarchical.ThrowableCollector;

public class ThrowableCollectorFactoryWrapper implements ThrowableCollector.Factory {

  private static final MethodHandles METHOD_HANDLES =
      new MethodHandles(ThrowableCollector.class.getClassLoader());
  private static final MethodHandle ABORTED_EXECUTION_PREDICATE_GETTER =
      METHOD_HANDLES.privateFieldGetter(ThrowableCollector.class, "abortedExecutionPredicate");

  private final ThrowableCollector.Factory delegate;
  private final ThreadLocal<Boolean> suppressFailures = ThreadLocal.withInitial(() -> false);
  private final ThreadLocal<TestExecutionPolicy> executionPolicy = new ThreadLocal<>();
  private final ThreadLocal<ThrowableCollector> collector = new ThreadLocal<>();

  public ThrowableCollectorFactoryWrapper(ThrowableCollector.Factory delegate) {
    this.delegate = delegate;
  }

  public void setSuppressFailures(boolean suppressFailures) {
    this.executionPolicy.remove();
    this.suppressFailures.set(suppressFailures);
  }

  public void setExecutionPolicy(TestExecutionPolicy executionPolicy) {
    this.suppressFailures.set(false);
    this.executionPolicy.set(executionPolicy);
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
     * when converting the final outcome to a TestExecutionResult (outside execute()), so that
     * JUnit Platform's exception precedence during execute()/cleanUp() is preserved (a cleanup
     * failure still replaces an earlier assumption abort) while suppressed failures report
     * "aborted" instead of "failed" so the build does not fail.
     */
    ThrowableCollector throwableCollector;
    TestExecutionPolicy policy = executionPolicy.get();
    if (policy != null) {
      Predicate<Throwable> delegatePredicate = extractAbortedExecutionPredicate(delegate);
      int[] executeDepth = new int[1];
      boolean[] decided = new boolean[2]; // [0] = decided, [1] = suppressed
      throwableCollector =
          new SuppressingThrowableCollector(
              t -> {
                if (delegatePredicate.test(t)) {
                  return true;
                }
                if (executeDepth[0] > 0) {
                  return false;
                }
                if (JUnitPlatformUtils.isExactAssumptionFailure(t)) {
                  return true;
                }
                if (!decided[0]) {
                  decided[1] = policy.suppressCurrentFailure(0L);
                  decided[0] = true;
                }
                if (decided[1]) {
                  TestEventsHandlerHolder.markCurrentAttemptFailureSuppressed(t);
                }
                return decided[1];
              },
              executeDepth);
    } else if (suppressFailures.get()) {
      Predicate<Throwable> delegatePredicate = extractAbortedExecutionPredicate(delegate);
      int[] executeDepth = new int[1];
      throwableCollector =
          new SuppressingThrowableCollector(
              t -> {
                if (delegatePredicate.test(t)) {
                  return true;
                }
                if (executeDepth[0] > 0) {
                  return false;
                }
                if (JUnitPlatformUtils.isExactAssumptionFailure(t)) {
                  return true;
                }
                TestEventsHandlerHolder.markCurrentAttemptFailureSuppressed(t);
                return true;
              },
              executeDepth);
    } else {
      throwableCollector = delegate.create();
    }
    collector.set(throwableCollector);
    return throwableCollector;
  }

  @SuppressWarnings("unchecked")
  private static Predicate<Throwable> extractAbortedExecutionPredicate(
      ThrowableCollector.Factory delegate) {
    if (delegate != null && ABORTED_EXECUTION_PREDICATE_GETTER != null) {
      ThrowableCollector delegateCollector = delegate.create();
      if (delegateCollector != null) {
        Predicate<Throwable> predicate =
            METHOD_HANDLES.invoke(ABORTED_EXECUTION_PREDICATE_GETTER, delegateCollector);
        if (predicate != null) {
          return predicate;
        }
      }
    }
    return JUnitPlatformUtils::isAssumptionFailure;
  }

  private static final class SuppressingThrowableCollector extends ThrowableCollector {
    private final int[] executeDepth;

    SuppressingThrowableCollector(
        Predicate<Throwable> abortedExecutionPredicate, int[] executeDepth) {
      super(abortedExecutionPredicate);
      this.executeDepth = executeDepth;
    }

    @Override
    public void execute(Executable executable) {
      executeDepth[0]++;
      try {
        super.execute(executable);
      } finally {
        executeDepth[0]--;
      }
    }
  }
}
