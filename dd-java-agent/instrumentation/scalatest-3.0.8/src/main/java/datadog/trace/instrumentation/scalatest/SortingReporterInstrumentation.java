package datadog.trace.instrumentation.scalatest;

import static datadog.trace.agent.tooling.bytebuddy.matcher.HierarchyMatchers.declaresMethod;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.isBridge;
import static net.bytebuddy.matcher.ElementMatchers.isDeclaredBy;
import static net.bytebuddy.matcher.ElementMatchers.isSynthetic;
import static net.bytebuddy.matcher.ElementMatchers.not;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.bootstrap.CallDepthThreadLocalMap;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.matcher.ElementMatcher;
import org.scalatest.Reporter;

/**
 * Advises event reporting on ScalaTest sorting reporters while preserving Scala 2 locking.
 *
 * <p>{@code TestSortingReporter} and {@code SuiteSortingReporter} mix in {@code
 * org.scalatest.CatchReporter} without overriding {@code apply(Event)}, implementing {@code
 * doApply(Event)} instead. On Scala 2, {@code apply(Event)} is a non-synthetic forwarder outside
 * {@code doApply(Event)}'s {@code ACC_SYNCHRONIZED} monitor, so advising {@code apply(Event)} keeps
 * {@link DatadogReporter#handle(org.scalatest.events.Event)} outside the reporter lock. On Scala 3,
 * {@code dotc} emits {@code apply(Event)} as {@code ACC_BRIDGE | ACC_SYNTHETIC} (skipped by
 * ByteBuddy's declared-method graph) and compiles {@code doApply(Event)} with an in-body {@code
 * monitorenter} instead of {@code ACC_SYNCHRONIZED}, so advising {@code doApply(Event)} only when
 * no non-synthetic {@code apply(Event)} is declared handles Scala 3 while keeping {@code
 * DatadogReporter.handle} outside the reporter monitor on both Scala 2 and Scala 3.
 */
public final class SortingReporterInstrumentation
    implements Instrumenter.ForKnownTypes, Instrumenter.HasMethodAdvice {

  @Override
  public String[] knownMatchingTypes() {
    return new String[] {
      "org.scalatest.tools.TestSortingReporter", "org.scalatest.tools.SuiteSortingReporter",
    };
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    ElementMatcher.Junction<MethodDescription> eventArgument =
        takesArguments(1).and(takesArgument(0, named("org.scalatest.events.Event")));
    ElementMatcher.Junction<MethodDescription> nonSyntheticApply =
        named("apply").and(eventArgument).and(not(isSynthetic())).and(not(isBridge()));
    transformer.applyAdvice(
        nonSyntheticApply.or(
            named("doApply")
                .and(eventArgument)
                .and(isDeclaredBy(not(declaresMethod(nonSyntheticApply))))),
        "datadog.trace.instrumentation.scalatest.DispatchEventAdvice");
    transformer.applyAdvice(
        named("fireReadyEvents"),
        SortingReporterInstrumentation.class.getName() + "$SuppressAsyncEventsAdvice");
  }

  /**
   * {@code fireReadyEvents} of {@link org.scalatest.tools.TestSortingReporter} and {@link
   * org.scalatest.tools.SuiteSortingReporter} releases buffered events, possibly from another
   * thread. We need to suppress them (by increasing the call depth so that {@link
   * DispatchEventAdvice} is aborted) as the same events are reported earlier synchronously from
   * {@code apply} / {@code doApply}.
   */
  public static class SuppressAsyncEventsAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void onAsyncEventsTrigger() {
      CallDepthThreadLocalMap.incrementCallDepth(Reporter.class);
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void afterAsyncEventsTrigger() {
      CallDepthThreadLocalMap.decrementCallDepth(Reporter.class);
    }
  }
}
