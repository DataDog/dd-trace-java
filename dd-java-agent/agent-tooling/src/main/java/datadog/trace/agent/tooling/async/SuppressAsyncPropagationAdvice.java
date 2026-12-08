package datadog.trace.agent.tooling.async;

import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.isContextCaptureEnabled;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.setContextCaptureEnabled;

import net.bytebuddy.asm.Advice;

/** Temporarily disables context capture while a matched method runs. */
public final class SuppressAsyncPropagationAdvice {

  @Advice.OnMethodEnter(suppress = Throwable.class)
  public static boolean before() {
    if (isContextCaptureEnabled()) {
      setContextCaptureEnabled(false);
      return true;
    }
    return false;
  }

  @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
  public static void after(@Advice.Enter boolean wasDisabled) {
    if (wasDisabled) {
      setContextCaptureEnabled(true);
    }
  }
}
