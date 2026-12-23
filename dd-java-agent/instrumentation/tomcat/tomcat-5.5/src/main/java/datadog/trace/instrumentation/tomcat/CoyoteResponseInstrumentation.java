package datadog.trace.instrumentation.tomcat;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import net.bytebuddy.asm.Advice;
import org.apache.coyote.Response;

/**
 * When a client disconnects during an async response, Tomcat calls {@code setStatus(500)} on the
 * coyote response even though another status was already sent. This keeps the status that was sent.
 */
@AutoService(InstrumenterModule.class)
public final class CoyoteResponseInstrumentation extends InstrumenterModule.Tracing
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {

  public CoyoteResponseInstrumentation() {
    super("tomcat");
  }

  @Override
  public String instrumentedType() {
    return "org.apache.coyote.Response";
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        named("setStatus").and(takesArguments(1)).and(takesArgument(0, int.class)),
        CoyoteResponseInstrumentation.class.getName() + "$SetStatusAdvice");
    transformer.applyAdvice(
        named("onWritePossible").and(takesArguments(0)),
        CoyoteResponseInstrumentation.class.getName() + "$OnWritePossibleAdvice");
  }

  public static class SetStatusAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void onSetStatus(
        @Advice.This final Response response, @Advice.Argument(0) final int status) {
      if (status == 500 && response.isCommitted()) {
        TomcatDecorator.saveSentStatus(response);
      }
    }
  }

  public static class OnWritePossibleAdvice {
    @Advice.OnMethodExit(suppress = Throwable.class, onThrowable = Throwable.class)
    public static void afterListener(
        @Advice.This final Response response, @Advice.Thrown final Throwable thrown) {
      if (thrown != null) {
        TomcatDecorator.onListenerFailure(response.getRequest(), thrown);
      }
    }
  }
}
