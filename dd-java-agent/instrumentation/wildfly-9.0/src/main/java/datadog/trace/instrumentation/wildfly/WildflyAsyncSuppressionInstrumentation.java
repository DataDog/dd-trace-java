package datadog.trace.instrumentation.wildfly;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.agent.tooling.async.AsyncPropagationSuppressingInstrumentation;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.matcher.ElementMatcher;

@AutoService(InstrumenterModule.class)
public final class WildflyAsyncSuppressionInstrumentation
    extends AsyncPropagationSuppressingInstrumentation implements Instrumenter.ForSingleType {

  @Override
  public String instrumentedType() {
    return "org.jboss.as.ejb3.timerservice.TimerServiceImpl";
  }

  @Override
  protected ElementMatcher<? super MethodDescription> suppressedMethods() {
    // EJB calendar timers recur through one-shot Timer.schedule calls. Each timeout must run
    // independently instead of passing the request context to every subsequent timeout.
    return named("scheduleTimeout");
  }
}
