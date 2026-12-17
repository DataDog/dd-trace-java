package datadog.trace.instrumentation.mcp_java2;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.returns;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import datadog.trace.agent.tooling.Instrumenter;

public class McpAsyncClientInstrumentation
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {
  @Override
  public String instrumentedType() {
    return "io.modelcontextprotocol.client.McpAsyncClient";
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    String advice = "datadog.trace.instrumentation.mcp_java2.McpAsyncClientV2Advice";
    transformer.applyAdvice(
        isMethod()
            .and(named("initialize"))
            .and(takesArguments(0))
            .and(returns(named("reactor.core.publisher.Mono"))),
        advice + "$InitializeAdvice");
    transformer.applyAdvice(
        isMethod()
            .and(named("listToolsInternal"))
            .and(takesArgument(1, named("java.lang.String")))
            .and(returns(named("reactor.core.publisher.Mono"))),
        advice + "$ListToolsAdvice");
    transformer.applyAdvice(
        isMethod()
            .and(named("callTool"))
            .and(takesArguments(1))
            .and(takesArgument(0, named("io.modelcontextprotocol.spec.McpSchema$CallToolRequest")))
            .and(returns(named("reactor.core.publisher.Mono"))),
        advice + "$CallToolAdvice");
    transformer.applyAdvice(
        isMethod().and(named("close")).and(takesArguments(0)), advice + "$CloseAdvice");
    transformer.applyAdvice(
        isMethod()
            .and(named("closeGracefully"))
            .and(takesArguments(0))
            .and(returns(named("reactor.core.publisher.Mono"))),
        advice + "$CloseGracefullyAdvice");
  }
}
