package datadog.trace.agent.tooling.async;

import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.isContextCaptureEnabled;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.setContextCaptureEnabled;

import net.bytebuddy.asm.Advice;

/**
 * Disables asynchronous context capture on entry to a matched method. If this advice disables
 * capture, it re-enables capture on both normal and exceptional exits.
 *
 * <p>Attaching a different context re-enables capture in the new scope.
 */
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
