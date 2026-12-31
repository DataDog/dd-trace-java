package datadog.trace.instrumentation.scalatest;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;
import datadog.trace.agent.tooling.Instrumenter;

public final class DispatchReporterInstrumentation
    implements Instrumenter.ForSingleType,
    Instrumenter.HasMethodAdvice
{
  @Override
  public String instrumentedType() {
    return "org.scalatest.DispatchReporter";
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        named("apply").and(takesArguments(1)).and(
            takesArgument(0, named("org.scalatest.events.Event"))
        ),
        "datadog.trace.instrumentation.scalatest.DispatchEventAdvice"
    );
  }
}
