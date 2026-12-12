package datadog.trace.instrumentation.scalatest;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static java.util.Arrays.asList;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.bootstrap.CallDepthThreadLocalMap;
import java.util.List;
import net.bytebuddy.asm.Advice;
import org.scalatest.Reporter;
import org.scalatest.events.Event;

@AutoService(InstrumenterModule.class)
public class ScalatestInstrumentation extends InstrumenterModule.CiVisibility {

  public ScalatestInstrumentation() {
    super("ci-visibility", "scalatest");
  }

  @Override
  public List<Instrumenter> typeInstrumentations() {
    return asList(new DispatchReporterInstrumentation(), new SortingReporterInstrumentation());
  }

  public static final class DispatchReporterInstrumentation
      implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {

    @Override
    public String instrumentedType() {
      return "org.scalatest.DispatchReporter";
    }

    @Override
    public void methodAdvice(MethodTransformer transformer) {
      transformer.applyAdvice(
          named("apply")
              .and(takesArguments(1))
              .and(takesArgument(0, named("org.scalatest.events.Event"))),
          ScalatestInstrumentation.class.getName() + "$DispatchEventAdvice");
    }
  }

  /**
   * Advises {@code doApply(Event)} instead of {@code apply(Event)} on sorting reporters: both
   * classes mix in {@code org.scalatest.CatchReporter} without overriding {@code apply(Event)}, and
   * Scala 3 emits the inherited {@code apply(Event)} trait forwarder as {@code ACC_BRIDGE |
   * ACC_SYNTHETIC}, which ByteBuddy's declared-method graph skips.
   */
  public static final class SortingReporterInstrumentation
      implements Instrumenter.ForKnownTypes, Instrumenter.HasMethodAdvice {

    @Override
    public String[] knownMatchingTypes() {
      return new String[] {
        "org.scalatest.tools.TestSortingReporter", "org.scalatest.tools.SuiteSortingReporter",
      };
    }

    @Override
    public void methodAdvice(MethodTransformer transformer) {
      transformer.applyAdvice(
          named("doApply")
              .and(takesArguments(1))
              .and(takesArgument(0, named("org.scalatest.events.Event"))),
          ScalatestInstrumentation.class.getName() + "$DispatchEventAdvice");
      transformer.applyAdvice(
          named("fireReadyEvents"),
          ScalatestInstrumentation.class.getName() + "$SuppressAsyncEventsAdvice");
    }
  }

  public static class DispatchEventAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void onDispatchEvent(@Advice.Argument(value = 0) Event event) {
      if (CallDepthThreadLocalMap.incrementCallDepth(Reporter.class) != 0) {
        // nested call
        return;
      }

      // Instead of registering our reporter using Scalatest's standard "-C" argument,
      // we hook into internal reporter.
      // The reason is that Scalatest invokes registered reporters in a separate thread,
      // while we need to process events in the thread where they originate.
      // This is required because test span has to be active in the thread where
      // corresponding test is being executed,
      // so that children spans and coverage records
      // could be properly associated with it.
      DatadogReporter.handle(event);
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void afterDispatchEvent() {
      CallDepthThreadLocalMap.decrementCallDepth(Reporter.class);
    }
  }

  /**
   * {@code fireReadyEvents} of {@link org.scalatest.tools.TestSortingReporter} and {@link
   * org.scalatest.tools.SuiteSortingReporter} releases buffered events, possibly from another
   * thread. We need to suppress them (by increasing the call depth so that {@link
   * DispatchEventAdvice} is aborted) as the same events are reported earlier synchronously from
   * {@code doApply}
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
