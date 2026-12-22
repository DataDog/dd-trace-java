package datadog.trace.instrumentation.springjms;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.isDeclaredBy;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.agent.tooling.async.AsyncPropagationSuppressingInstrumentation;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.matcher.ElementMatcher;

@AutoService(InstrumenterModule.class)
public final class SpringJmsAsyncSuppressionInstrumentation
    extends AsyncPropagationSuppressingInstrumentation implements Instrumenter.ForSingleType {

  @Override
  public String instrumentedType() {
    return "org.springframework.jms.listener.DefaultMessageListenerContainer";
  }

  @Override
  protected ElementMatcher<? super MethodDescription> suppressedMethods() {
    return named("doRescheduleTask").and(isDeclaredBy(named(instrumentedType())));
  }
}
