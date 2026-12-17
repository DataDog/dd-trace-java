package datadog.trace.instrumentation.mcp_java2;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.returns;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import datadog.trace.agent.tooling.Instrumenter;

public class McpClientSessionInstrumentation
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {
  @Override
  public String instrumentedType() {
    return "io.modelcontextprotocol.spec.McpClientSession";
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        isMethod()
            .and(named("sendRequest"))
            .and(takesArguments(3))
            .and(takesArgument(0, named("java.lang.String")))
            .and(returns(named("reactor.core.publisher.Mono"))),
        "datadog.trace.instrumentation.mcp_java2.McpClientSessionV2Advice$SendRequestAdvice");
  }
}
