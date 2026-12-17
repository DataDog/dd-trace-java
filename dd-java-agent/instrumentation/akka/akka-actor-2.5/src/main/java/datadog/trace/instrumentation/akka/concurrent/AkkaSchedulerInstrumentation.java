package datadog.trace.instrumentation.akka.concurrent;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.currentContext;
import static datadog.trace.bootstrap.instrumentation.java.concurrent.AdviceUtils.shouldCapture;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.nameEndsWith;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;

import com.google.auto.service.AutoService;
import datadog.context.Context;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.api.InstrumenterConfig;
import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.bootstrap.instrumentation.java.concurrent.RunnableWrapper;
import datadog.trace.bootstrap.instrumentation.java.concurrent.State;
import java.util.Collections;
import java.util.Map;
import net.bytebuddy.asm.Advice;

/** Active span capturing and continuation for Akka's async scheduled tasks. */
@AutoService(InstrumenterModule.class)
public class AkkaSchedulerInstrumentation extends InstrumenterModule.ContextTracking
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {

  public AkkaSchedulerInstrumentation() {
    super("java_concurrent", "akka_concurrent", "akka_scheduler");
  }

  @Override
  protected boolean defaultEnabled() {
    return InstrumenterConfig.get().isAkkaSchedulerEnabled();
  }

  @Override
  public Map<String, String> contextStore() {
    return Collections.singletonMap(Runnable.class.getName(), State.class.getName());
  }

  @Override
  public String instrumentedType() {
    return "akka.actor.LightArrayRevolverScheduler";
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        isMethod()
            .and(nameEndsWith("schedule"))
            .and(takesArgument(0, named("scala.concurrent.ExecutionContext")))
            .and(takesArgument(1, Runnable.class))
            .and(takesArgument(2, named("scala.concurrent.duration.FiniteDuration"))),
        getClass().getName() + "$Schedule");
  }

  public static final class Schedule {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static State schedule(@Advice.Argument(value = 1, readOnly = false) Runnable runnable) {
      if (runnable == null) {
        return null;
      }
      // Each scheduled occurrence owns its state, even when the application reuses a Runnable.
      runnable = new RunnableWrapper(runnable);
      Context context = currentContext();
      if (!shouldCapture(context)) {
        return null;
      }
      State state =
          InstrumentationContext.get(Runnable.class, State.class)
              .getOrCreate(runnable, State.FACTORY);
      return state.captureAndSetContinuation(context) ? state : null;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void exit(@Advice.Enter State state, @Advice.Thrown Throwable throwable) {
      if (state != null && throwable != null) {
        state.closeContinuation();
      }
    }
  }
}
