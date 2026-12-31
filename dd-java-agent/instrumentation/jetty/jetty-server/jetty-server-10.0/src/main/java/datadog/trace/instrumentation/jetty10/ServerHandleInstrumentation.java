package datadog.trace.instrumentation.jetty10;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;
import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;

@AutoService(InstrumenterModule.class)
public class ServerHandleInstrumentation extends InstrumenterModule.Tracing
    implements Instrumenter.ForSingleType,
    Instrumenter.HasMethodAdvice
{
  public ServerHandleInstrumentation() {
    super("jetty");
  }

  @Override
  public String muzzleDirective() {
    return "after_10";
  }

  @Override
  public String instrumentedType() {
    return "org.eclipse.jetty.server.Server";
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        named("handle")
          .or(named("handleAsync"))
          .and(takesArguments(1))
          .and(takesArgument(0, named("org.eclipse.jetty.server.HttpChannel"))),
        packageName + ".ServerHandleAdvice"
    );
  }
}
