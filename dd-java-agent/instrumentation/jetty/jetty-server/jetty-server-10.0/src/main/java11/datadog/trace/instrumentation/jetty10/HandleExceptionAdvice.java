package datadog.trace.instrumentation.jetty10;

import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.currentSpan;

import datadog.appsec.api.blocking.BlockingException;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import net.bytebuddy.asm.Advice;

class HandleExceptionAdvice {
  @Advice.OnMethodEnter(suppress = Throwable.class)
  static void enter(@Advice.Argument(0) Throwable t) {
    if (!(t instanceof BlockingException)) {
      return;
    }

    AgentSpan agentSpan = currentSpan();
    if (agentSpan == null) {
      return;
    }
    JettyDecorator.DECORATE.onError(agentSpan, t);
  }
}
