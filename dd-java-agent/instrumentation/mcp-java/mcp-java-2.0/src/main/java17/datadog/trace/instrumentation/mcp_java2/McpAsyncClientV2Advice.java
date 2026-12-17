package datadog.trace.instrumentation.mcp_java2;

import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.instrumentation.mcp_java.McpClientHelper;
import datadog.trace.instrumentation.mcp_java.McpClientState;
import io.modelcontextprotocol.client.McpAsyncClient;
import io.modelcontextprotocol.spec.McpSchema;
import net.bytebuddy.asm.Advice;
import reactor.core.publisher.Mono;

public final class McpAsyncClientV2Advice {
  private McpAsyncClientV2Advice() {}

  public static final class InitializeAdvice {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void exit(
        @Advice.This final McpAsyncClient client,
        @Advice.Return(readOnly = false) Mono<McpSchema.InitializeResult> result) {
      result =
          McpClientHelper.wrapInitialize(
              client,
              InstrumentationContext.get(McpAsyncClient.class, McpClientState.class),
              result);
    }
  }

  public static final class ListToolsAdvice {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void exit(
        @Advice.This final McpAsyncClient client,
        @Advice.Argument(1) final String cursor,
        @Advice.Return(readOnly = false) Mono<McpSchema.ListToolsResult> result) {
      result =
          McpClientHelper.wrapListTools(
              client,
              InstrumentationContext.get(McpAsyncClient.class, McpClientState.class),
              cursor,
              result,
              ToolSchemaAdapterV2.INSTANCE);
    }
  }

  public static final class CallToolAdvice {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void exit(
        @Advice.This final McpAsyncClient client,
        @Advice.Argument(0) final McpSchema.CallToolRequest request,
        @Advice.Return(readOnly = false) Mono<McpSchema.CallToolResult> result) {
      result =
          McpClientHelper.wrapCallTool(
              client,
              InstrumentationContext.get(McpAsyncClient.class, McpClientState.class),
              request,
              result);
    }
  }

  public static final class CloseAdvice {
    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void exit(
        @Advice.This final McpAsyncClient client, @Advice.Thrown final Throwable err) {
      McpClientHelper.onClose(
          client, InstrumentationContext.get(McpAsyncClient.class, McpClientState.class), err);
    }
  }

  public static final class CloseGracefullyAdvice {
    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void exit(
        @Advice.This final McpAsyncClient client,
        @Advice.Return(readOnly = false) Mono<Void> result,
        @Advice.Thrown final Throwable err) {
      if (err != null) {
        McpClientHelper.onClose(
            client, InstrumentationContext.get(McpAsyncClient.class, McpClientState.class), err);
      } else {
        result =
            McpClientHelper.wrapCloseGracefully(
                client,
                InstrumentationContext.get(McpAsyncClient.class, McpClientState.class),
                result);
      }
    }
  }
}
