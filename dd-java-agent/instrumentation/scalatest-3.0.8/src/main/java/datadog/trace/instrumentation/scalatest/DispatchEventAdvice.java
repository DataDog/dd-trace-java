package datadog.trace.instrumentation.scalatest;

import datadog.trace.bootstrap.CallDepthThreadLocalMap;
import net.bytebuddy.asm.Advice;
import org.scalatest.Reporter;
import org.scalatest.events.Event;

public class DispatchEventAdvice {
  @Advice.OnMethodEnter(suppress = Throwable.class)
  public static void onDispatchEvent(@Advice.Argument(value = 0) Event event) {
    if (CallDepthThreadLocalMap.incrementCallDepth(Reporter.class) != 0) {
      // nested call
      return;
    }

    // Instead of registering our reporter using Scalatest's standard "-C" argument,
    // we hook into internal reporter.
    // The reason is that Scalatest invokes registered reporters in a separate thread,
    // while we need to process events in the thread where they originate.
    // This is required because test span has to be active in the thread where
    // corresponding test is being executed,
    // so that children spans and coverage records
    // could be properly associated with it.
    DatadogReporter.handle(event);
  }

  @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
  public static void afterDispatchEvent() {
    CallDepthThreadLocalMap.decrementCallDepth(Reporter.class);
  }
}
