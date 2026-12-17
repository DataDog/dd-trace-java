package datadog.trace.instrumentation.akka.concurrent;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.namedOneOf;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.api.InstrumenterConfig;
import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.bootstrap.instrumentation.java.concurrent.State;
import java.util.Collections;
import java.util.Map;
import net.bytebuddy.asm.Advice;

/** Releases scheduled context when Akka cancels a task or its executor rejects it. */
@AutoService(InstrumenterModule.class)
public final class AkkaSchedulerTaskInstrumentation extends InstrumenterModule.ContextTracking
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {
  public AkkaSchedulerTaskInstrumentation() {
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
    return "akka.actor.LightArrayRevolverScheduler$TaskHolder";
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        isMethod().and(namedOneOf("cancel", "executeTask")).and(takesArguments(0)),
        getClass().getName() + "$CancelOrReject");
  }

  public static final class CancelOrReject {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static State enter(@Advice.FieldValue("task") Runnable task) {
      return InstrumentationContext.get(Runnable.class, State.class).get(task);
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void exit(
        @Advice.Enter State state,
        @Advice.Origin("#m") String method,
        @Advice.Return boolean success,
        @Advice.Thrown Throwable throwable) {
      // cancel returns true when it discards the task; executeTask returns false on rejection.
      if (state != null && (throwable != null || "cancel".equals(method) == success)) {
        state.closeContinuation();
      }
    }
  }
}
