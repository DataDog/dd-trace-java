package datadog.trace.instrumentation.akka.concurrent;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.namedOneOf;
import static datadog.trace.bootstrap.instrumentation.java.concurrent.AdviceUtils.endTaskScope;
import static datadog.trace.bootstrap.instrumentation.java.concurrent.AdviceUtils.startTaskScope;
import static net.bytebuddy.matcher.ElementMatchers.isConstructor;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import com.google.auto.service.AutoService;
import datadog.context.ContextScope;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.api.InstrumenterConfig;
import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.bootstrap.instrumentation.java.concurrent.State;
import java.util.Collections;
import java.util.Map;
import net.bytebuddy.asm.Advice;

/** Owns scheduled context until Akka executes, cancels, or rejects the task. */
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
    return Collections.singletonMap(
        "akka.actor.LightArrayRevolverScheduler$TaskHolder", State.class.getName());
  }

  @Override
  public String instrumentedType() {
    return "akka.actor.LightArrayRevolverScheduler$TaskHolder";
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(isConstructor(), getClass().getName() + "$Construct");
    transformer.applyAdvice(
        isMethod().and(namedOneOf("run", "executeTask")).and(takesArguments(0)),
        getClass().getName() + "$Execute");
    transformer.applyAdvice(
        isMethod().and(named("cancel")).and(takesArguments(0)), getClass().getName() + "$Cancel");
  }

  public static final class Construct {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void exit(@Advice.This Object holder) {
      AkkaSchedulerContext.attach(
          holder,
          InstrumentationContext.<Object, State>get(
              "akka.actor.LightArrayRevolverScheduler$TaskHolder",
              "datadog.trace.bootstrap.instrumentation.java.concurrent.State"));
    }
  }

  public static final class Execute {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static ContextScope enter(@Advice.This Object holder) {
      return startTaskScope(
          InstrumentationContext.<Object, State>get(
              "akka.actor.LightArrayRevolverScheduler$TaskHolder",
              "datadog.trace.bootstrap.instrumentation.java.concurrent.State"),
          holder);
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void exit(@Advice.Enter ContextScope scope) {
      endTaskScope(scope);
    }
  }

  public static final class Cancel {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void exit(@Advice.This Object holder, @Advice.Return boolean cancelled) {
      if (cancelled) {
        State state =
            InstrumentationContext.<Object, State>get(
                    "akka.actor.LightArrayRevolverScheduler$TaskHolder",
                    "datadog.trace.bootstrap.instrumentation.java.concurrent.State")
                .get(holder);
        if (state != null) {
          state.closeContinuation();
        }
      }
    }
  }
}
