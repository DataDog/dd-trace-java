package datadog.trace.instrumentation.tomcat;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import net.bytebuddy.asm.Advice;
import org.apache.coyote.Request;

/** Tells a failure of the application's read listener from a client disconnect. */
@AutoService(InstrumenterModule.class)
public final class CoyoteRequestInstrumentation extends InstrumenterModule.Tracing
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {

  public CoyoteRequestInstrumentation() {
    super("tomcat");
  }

  @Override
  public String instrumentedType() {
    return "org.apache.coyote.Request";
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        named("onDataAvailable").and(takesArguments(0)),
        CoyoteRequestInstrumentation.class.getName() + "$OnDataAvailableAdvice");
  }

  public static class OnDataAvailableAdvice {
    @Advice.OnMethodExit(suppress = Throwable.class, onThrowable = Throwable.class)
    public static void afterListener(
        @Advice.This final Request request, @Advice.Thrown final Throwable thrown) {
      if (thrown != null) {
        TomcatDecorator.onListenerFailure(request, thrown);
      }
    }
  }
}
