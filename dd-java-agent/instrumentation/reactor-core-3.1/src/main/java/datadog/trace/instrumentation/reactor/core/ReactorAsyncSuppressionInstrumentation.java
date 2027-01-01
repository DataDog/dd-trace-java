package datadog.trace.instrumentation.reactor.core;

import static net.bytebuddy.matcher.ElementMatchers.isTypeInitializer;
import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.agent.tooling.async.AsyncPropagationSuppressingInstrumentation;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.matcher.ElementMatcher;

@AutoService(InstrumenterModule.class)
public final class ReactorAsyncSuppressionInstrumentation
    extends AsyncPropagationSuppressingInstrumentation implements Instrumenter.ForKnownTypes
{
  @Override
  public String[] knownMatchingTypes() {
    return new String[] {
        "reactor.core.scheduler.SchedulerTask",
        "reactor.core.scheduler.WorkerTask"
    };
  }

  @Override
  protected ElementMatcher<? super MethodDescription> suppressedMethods() {
    return isTypeInitializer();
  }
}
