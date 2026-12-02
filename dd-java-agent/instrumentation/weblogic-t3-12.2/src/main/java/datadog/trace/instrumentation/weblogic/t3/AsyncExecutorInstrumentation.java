package datadog.trace.instrumentation.weblogic.t3;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.bootstrap.instrumentation.java.concurrent.AdviceUtils.cancelTask;
import static datadog.trace.bootstrap.instrumentation.java.concurrent.AdviceUtils.capture;
import static datadog.trace.bootstrap.instrumentation.java.concurrent.AdviceUtils.endTaskScope;
import static datadog.trace.bootstrap.instrumentation.java.concurrent.AdviceUtils.startTaskScope;
import static java.util.Collections.singletonMap;
import static net.bytebuddy.matcher.ElementMatchers.isConstructor;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import com.google.auto.service.AutoService;
import datadog.context.ContextScope;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.bootstrap.instrumentation.java.concurrent.State;
import java.util.Map;
import net.bytebuddy.asm.Advice;
import weblogic.ejb.container.internal.AsyncExecutor;

/**
 * Carries the context of the thread that dispatches an EJB {@code @Asynchronous} invocation into
 * the work manager thread that runs it.
 *
 * <p>WebLogic runs {@code @Asynchronous void} methods (and any asynchronous method it does not
 * complete inline) through an {@code AsyncExecutor} scheduled on a self-tuning work manager after
 * the remote request has been dispatched. The context extracted by {@link T3ServerInstrumentation}
 * is only active while {@code Skeleton.invoke} runs, and work managers are not {@code
 * java.util.concurrent} executors, so without this the asynchronous method would start a new trace.
 */
@AutoService(InstrumenterModule.class)
public final class AsyncExecutorInstrumentation extends InstrumenterModule.ContextTracking
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {
  public AsyncExecutorInstrumentation() {
    super("weblogic-t3");
  }

  @Override
  protected boolean defaultEnabled() {
    return false;
  }

  @Override
  public String instrumentedType() {
    return "weblogic.ejb.container.internal.AsyncExecutor";
  }

  @Override
  public Map<String, String> contextStore() {
    return singletonMap("weblogic.ejb.container.internal.AsyncExecutor", State.class.getName());
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    // The executor is created on the thread that dispatches the invocation (the T3 request thread
    // for a remote call), so its context is captured there.
    transformer.applyAdvice(isConstructor(), getClass().getName() + "$CaptureAdvice");
    transformer.applyAdvice(
        named("run").and(takesArguments(0)), getClass().getName() + "$RunAdvice");
    transformer.applyAdvice(
        named("cancel").and(takesArguments(1)).and(takesArgument(0, boolean.class)),
        getClass().getName() + "$CancelAdvice");
  }

  @SuppressWarnings("rawtypes")
  public static final class CaptureAdvice {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void onExit(@Advice.This AsyncExecutor executor) {
      capture(InstrumentationContext.get(AsyncExecutor.class, State.class), executor);
    }
  }

  @SuppressWarnings("rawtypes")
  public static final class RunAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static ContextScope onEnter(@Advice.This AsyncExecutor executor) {
      return startTaskScope(InstrumentationContext.get(AsyncExecutor.class, State.class), executor);
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void onExit(@Advice.Enter ContextScope scope) {
      endTaskScope(scope);
    }
  }

  /** A cancelled invocation never runs; release its continuation so the trace is not held open. */
  @SuppressWarnings("rawtypes")
  public static final class CancelAdvice {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void onExit(
        @Advice.This AsyncExecutor executor, @Advice.Return boolean cancelled) {
      if (cancelled) {
        cancelTask(InstrumentationContext.get(AsyncExecutor.class, State.class), executor);
      }
    }
  }
}
