package datadog.trace.instrumentation.mcp_java2;

import datadog.trace.instrumentation.mcp_java.McpClientHelper;
import net.bytebuddy.asm.Advice;

public final class McpClientSessionV2Advice {
  private McpClientSessionV2Advice() {}

  public static final class SendRequestAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void enter(@Advice.Argument(value = 1, readOnly = false) Object requestParams) {
      requestParams = McpClientHelper.injectTraceContext(requestParams);
    }
  }
}
