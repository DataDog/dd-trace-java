package datadog.trace.instrumentation.akkahttp;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.isDeclaredBy;
import static net.bytebuddy.matcher.ElementMatchers.takesNoArguments;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.agent.tooling.async.AsyncPropagationSuppressingInstrumentation;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.matcher.ElementMatcher;

@AutoService(InstrumenterModule.class)
public final class AkkaHttpAsyncSuppressionInstrumentation
    extends AsyncPropagationSuppressingInstrumentation implements Instrumenter.ForSingleType {

  @Override
  public String instrumentedType() {
    return "akka.http.impl.engine.server.HttpServerBluePrint$TimeoutAccessImpl";
  }

  @Override
  protected ElementMatcher<? super MethodDescription> suppressedMethods() {
    // Timeout cancellation is housekeeping; its request-entity future may never complete.
    return named("clear").and(takesNoArguments()).and(isDeclaredBy(named(instrumentedType())));
  }
}
