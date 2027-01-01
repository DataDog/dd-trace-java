package datadog.trace.instrumentation.okhttp3;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.namedOneOf;
import static net.bytebuddy.matcher.ElementMatchers.isDeclaredBy;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.returns;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;
import static net.bytebuddy.matcher.ElementMatchers.takesNoArguments;
import com.google.auto.service.AutoService;
import datadog.appsec.api.blocking.BlockingException;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import net.bytebuddy.asm.Advice;
import okhttp3.Call;
import okhttp3.Callback;

/**
 * Completes the user {@link Callback} of an async OkHttp call blocked by AppSec on the dispatcher
 * thread. Older OkHttp versions only catch {@code IOException} in {@code AsyncCall}, so without
 * this the callback is never called and the application can hang.
 */
@AutoService(InstrumenterModule.class)
public class AppSecAsyncCallInstrumentation extends InstrumenterModule.AppSec
    implements Instrumenter.ForKnownTypes,
    Instrumenter.HasMethodAdvice
{
  public AppSecAsyncCallInstrumentation() {
    super("okhttp", "okhttp-3");
  }

  /**
   * Applies after the {@code Runnable} instrumentation (order 0): on OkHttp 4.0-4.2 both advise
   * {@code AsyncCall.run()}, and the user callback that {@link AppSecBlockingCallback#onBlocked}
   * completes must run before the propagated task scope closes.
   */
  @Override
  public int order() {
    return 1;
  }

  @Override
  public String[] knownMatchingTypes() {
    return new String[] {
        "okhttp3.RealCall", // 3.x
        "okhttp3.RealCall$AsyncCall",
        "okhttp3.internal.connection.RealCall", // 4.x, 5.x
        "okhttp3.internal.connection.RealCall$AsyncCall"
    };
  }

  @Override
  public void methodAdvice(final MethodTransformer transformer) {
    // enqueue(Callback, boolean) of 3.0-3.3 (websockets) is excluded on purpose
    transformer.applyAdvice(
        isMethod()
          .and(named("enqueue"))
          .and(takesArguments(1))
          .and(takesArgument(0, named("okhttp3.Callback"))),
        AppSecAsyncCallInstrumentation.class.getName() + "$EnqueueAdvice"
    );
    // execute() in 3.x, run() in 4.x/5.x; restricted to AsyncCall so the sync RealCall.execute()
    // keeps throwing the BlockingException
    transformer.applyAdvice(
        isMethod()
          .and(
              isDeclaredBy(
                  namedOneOf(
                      "okhttp3.RealCall$AsyncCall",
                      "okhttp3.internal.connection.RealCall$AsyncCall"
                  )
              )
          )
          .and(namedOneOf("execute", "run"))
          .and(takesNoArguments())
          .and(returns(void.class)),
        AppSecAsyncCallInstrumentation.class.getName() + "$AsyncCallAdvice"
    );
  }

  public static class EnqueueAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static AppSecBlockingCallback wrapCallback(
        @Advice.This final Call call,
        @Advice.Argument(value = 0, readOnly = false) Callback callback
    ) {
      if (callback != null && !(callback instanceof AppSecBlockingCallback)) {
        callback = new AppSecBlockingCallback(call, callback);
      }
      if (callback instanceof AppSecBlockingCallback) {
        final AppSecBlockingCallback wrapper = (AppSecBlockingCallback) callback;
        wrapper.enterEnqueue();
        return wrapper;
      }
      return null;
    }

    // only writes a field, so it cannot replace an exception thrown by enqueue()
    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void unmarkEnqueue(@Advice.Enter final AppSecBlockingCallback wrapper) {
      if (wrapper != null) {
        wrapper.exitEnqueue();
      }
    }
  }

  public static class AsyncCallAdvice {
    // no suppress: if the user callback throws, the BlockingException must still be cleared
    @SuppressWarnings("bytebuddy-exception-suppression")
    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void onExit(
        @Advice.FieldValue("responseCallback") final Callback callback,
        @Advice.Thrown(readOnly = false) Throwable thrown
    ) {
      // an inline run inside enqueue() keeps the pre-existing propagation out of enqueue()
      if (thrown instanceof BlockingException
          && callback instanceof AppSecBlockingCallback
          && !((AppSecBlockingCallback) callback).isRunningInsideEnqueue()) {
        final AppSecBlockingCallback wrapper = (AppSecBlockingCallback) callback;
        final BlockingException blocked = (BlockingException) thrown;
        try {
          wrapper.onBlocked(blocked);
        } finally {
          // rethrowing only reaches the UncaughtExceptionHandler: log it at debug level instead
          wrapper.onCleared(blocked);
          thrown = null;
        }
      }
    }
  }
}
