package datadog.trace.instrumentation.netty4.promise;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.isPublic;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.bootstrap.instrumentation.java.concurrent.ForeignFutureBridge;
import datadog.trace.bootstrap.instrumentation.java.concurrent.LogicalFutureState;
import io.netty.util.concurrent.DefaultPromise;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import net.bytebuddy.asm.Advice;

/**
 * Ends the CPA segment of a task that blocks in {@code DefaultPromise.await*} ({@code sync} and
 * {@code get} end there) and links it to the task that completes the promise, or to 0 when the
 * completer is outside the trace. The completion methods name the completer before the promise
 * wakes its waiters.
 */
@AutoService(InstrumenterModule.class)
public class NettyPromiseWaitInstrumentation extends InstrumenterModule.ContextTracking
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {

  public NettyPromiseWaitInstrumentation() {
    super("netty-promise");
  }

  @Override
  protected boolean defaultEnabled() {
    return false;
  }

  @Override
  public String instrumentedType() {
    return "io.netty.util.concurrent.DefaultPromise";
  }

  @Override
  public String[] helperClassNames() {
    return new String[] {
      packageName + ".NettyCompletion", packageName + ".NettyCompletion$Bridge",
    };
  }

  @Override
  public Map<String, String> contextStore() {
    Map<String, String> stores = new HashMap<>(2);
    stores.put("io.netty.util.concurrent.DefaultPromise", ForeignFutureBridge.class.getName());
    stores.put(CompletableFuture.class.getName(), LogicalFutureState.class.getName());
    return stores;
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        named("await").or(named("awaitUninterruptibly")).and(isPublic()),
        NettyPromiseWaitInstrumentation.class.getName() + "$Wait");
    transformer.applyAdvice(
        named("setSuccess")
            .or(named("trySuccess"))
            .or(named("setFailure"))
            .or(named("tryFailure"))
            .or(named("cancel"))
            .and(isPublic())
            .and(takesArguments(1)),
        NettyPromiseWaitInstrumentation.class.getName() + "$Complete");
  }

  public static class Wait {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static Object enter(@Advice.This final DefaultPromise<?> promise) {
      return NettyCompletion.enterWait(
          promise,
          InstrumentationContext.get(DefaultPromise.class, ForeignFutureBridge.class),
          InstrumentationContext.get(CompletableFuture.class, LogicalFutureState.class));
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void exit(@Advice.Enter final Object wait) {
      if (wait != null) {
        ForeignFutureBridge.exitWait(
            InstrumentationContext.get(CompletableFuture.class, LogicalFutureState.class), wait);
      }
    }
  }

  public static class Complete {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void enter(@Advice.This final DefaultPromise<?> promise) {
      ForeignFutureBridge.onCompletion(
          InstrumentationContext.get(DefaultPromise.class, ForeignFutureBridge.class), promise);
    }
  }
}
