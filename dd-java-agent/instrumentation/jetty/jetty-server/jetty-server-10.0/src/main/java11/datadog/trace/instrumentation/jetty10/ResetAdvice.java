package datadog.trace.instrumentation.jetty10;

import static datadog.trace.instrumentation.jetty10.JettyDecorator.DECORATE;
import datadog.trace.instrumentation.jetty.JettyRequestCompletion;
import net.bytebuddy.asm.Advice;
import org.eclipse.jetty.server.HttpChannel;

/**
 * Finishes the server span when Jetty resets the channel after sending the response.
 */
public class ResetAdvice {
  @Advice.OnMethodEnter(suppress = Throwable.class)
  public static void stopSpan(@Advice.This final HttpChannel channel) {
    DECORATE.finishSpan(channel, null);
  }

  public static class CompletionFailureAdvice {
    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void onExit(@Advice.This HttpChannel channel, @Advice.Thrown Throwable failure) {
      if (failure != null) {
        JettyRequestCompletion.recordFailure(channel.getRequest(), failure);
      }
    }
  }

  public static class AbortAdvice {
    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void onExit(
        @Advice.This HttpChannel channel,
        @Advice.Argument(0) Throwable failure
    ) {
      if (failure != null) {
        DECORATE.finishSpan(channel, failure);
      }
    }
  }
}
