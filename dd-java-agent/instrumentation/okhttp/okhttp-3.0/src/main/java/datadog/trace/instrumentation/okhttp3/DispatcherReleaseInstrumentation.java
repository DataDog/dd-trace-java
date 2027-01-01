package datadog.trace.instrumentation.okhttp3;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.namedOneOf;
import static datadog.trace.bootstrap.instrumentation.java.concurrent.AdviceUtils.cancelTask;
import static java.util.Arrays.asList;
import static java.util.Collections.singletonMap;
import static net.bytebuddy.matcher.ElementMatchers.nameEndsWith;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.api.InstrumenterConfig;
import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.bootstrap.instrumentation.java.concurrent.State;
import java.util.Map;
import net.bytebuddy.asm.Advice;

/**
 * Releases the continuation {@link AsyncCallInstrumentation} (and its {@code okhttp-4.0}
 * counterpart) captured, when {@code AsyncCall.run()} will never consume it.
 *
 * <p>A call the dispatcher's executor rejects never runs; a virtual-thread executor that has shut
 * down, for instance, calls no {@code RejectedExecutionHandler}, so the executor instrumentation
 * can't release it either. OkHttp reports the rejection in one of two ways here:
 *
 * <ul>
 *   <li>{@code Dispatcher.finished(AsyncCall)}, which OkHttp also calls at the end of every run;
 *       after a run the continuation was already consumed, so releasing is a no-op. 4.x+ spells it
 *       {@code finished$okhttp} (a Kotlin {@code internal} function).
 *   <li>Older 3.x versions let the rejection escape {@code Dispatcher.enqueue(AsyncCall)}.
 * </ul>
 *
 * <p>OkHttp 5.x can also fail a call before handing it to the executor; the {@code okhttp-4.0}
 * module releases on that path. {@code okhttp3.Dispatcher} keeps its name in 3.x through 5.x.
 */
@AutoService(InstrumenterModule.class)
public final class DispatcherReleaseInstrumentation extends InstrumenterModule.ContextTracking
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {

  public DispatcherReleaseInstrumentation() {
    super("okhttp", "okhttp-3");
  }

  @Override
  public String muzzleDirective() {
    return "okhttp-dispatcher";
  }

  /** Enabled exactly when the captures it releases are. */
  @Override
  public boolean isEnabled() {
    return super.isEnabled()
        && InstrumenterConfig.get()
            .isIntegrationEnabled(asList("java_concurrent", "runnable"), defaultEnabled());
  }

  @Override
  public String instrumentedType() {
    return "okhttp3.Dispatcher";
  }

  @Override
  public Map<String, String> contextStore() {
    return singletonMap("java.lang.Runnable", State.class.getName());
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        namedOneOf("finished", "finished$okhttp")
            .and(takesArguments(1))
            .and(takesArgument(0, nameEndsWith("RealCall$AsyncCall"))),
        getClass().getName() + "$Finished");
    transformer.applyAdvice(
        namedOneOf("enqueue", "enqueue$okhttp")
            .and(takesArguments(1))
            .and(takesArgument(0, nameEndsWith("RealCall$AsyncCall"))),
        getClass().getName() + "$Enqueue");
  }

  public static final class Finished {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void release(@Advice.Argument(0) Runnable asyncCall) {
      cancelTask(InstrumentationContext.get(Runnable.class, State.class), asyncCall);
    }
  }

  public static final class Enqueue {
    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void releaseIfRejected(
        @Advice.Argument(0) Runnable asyncCall, @Advice.Thrown Throwable thrown) {
      if (thrown != null) {
        cancelTask(InstrumentationContext.get(Runnable.class, State.class), asyncCall);
      }
    }
  }
}
