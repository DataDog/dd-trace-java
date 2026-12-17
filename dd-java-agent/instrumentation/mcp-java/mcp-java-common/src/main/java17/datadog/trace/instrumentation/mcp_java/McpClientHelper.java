package datadog.trace.instrumentation.mcp_java;

import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.instrumentation.api.Tags;
import io.modelcontextprotocol.client.McpAsyncClient;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import org.reactivestreams.Subscription;
import reactor.core.CoreSubscriber;
import reactor.core.publisher.Mono;
import reactor.util.context.Context;

public final class McpClientHelper {
  private static final String CLIENT_SESSION_SPAN_NAME = "MCP Client Session";
  private static final String CLIENT_INITIALIZE_SPAN_NAME = "MCP Client Initialize";
  private static final String CLIENT_LIST_TOOLS_SPAN_NAME = "MCP Client list Tools";
  private static final String CLIENT_TOOL_CALL_SPAN_PREFIX = "MCP Client Tool Call: ";

  private McpClientHelper() {}

  public static Mono<McpSchema.InitializeResult> wrapInitialize(
      McpAsyncClient client,
      ContextStore<McpAsyncClient, McpClientState> store,
      Mono<McpSchema.InitializeResult> delegate) {
    if (delegate == null) {
      return null;
    }
    return new McpTracedMono<>(
        delegate,
        () -> {
          McpClientState state = getOrStartSession(client, store);
          return McpDecorator.DECORATE.startSpan(
              McpCommonTags.CLIENT_INITIALIZE_OPERATION,
              Tags.SPAN_KIND_CLIENT,
              Tags.LLMOBS_TASK_SPAN_KIND,
              CLIENT_INITIALIZE_SPAN_NAME,
              null,
              state.sessionSpanData);
        },
        (spanData, result) -> {
          if (result != null) {
            McpDecorator.DECORATE.setOutput(
                spanData.span, McpSchemaSerializer.serializeInitializeResult(result));
            McpSchema.Implementation serverInfo = result.serverInfo();
            McpClientState state = store.get(client);
            if (state != null && serverInfo != null) {
              state.updateServerInfo(serverInfo.name(), serverInfo.version(), serverInfo.title());
            }
          }
          return result;
        },
        null);
  }

  public static Mono<McpSchema.ListToolsResult> wrapListTools(
      McpAsyncClient client,
      ContextStore<McpAsyncClient, McpClientState> store,
      String cursor,
      Mono<McpSchema.ListToolsResult> delegate,
      ToolSchemaAdapter adapter) {
    if (delegate == null) {
      return null;
    }
    return new McpTracedMono<>(
        delegate,
        () -> {
          McpClientState state = store.get(client);
          McpSpanData fallback =
              state != null && !state.isFinished() ? state.sessionSpanData : null;
          McpSpanData spanData =
              McpDecorator.DECORATE.startSpan(
                  McpCommonTags.CLIENT_LIST_TOOLS_OPERATION,
                  Tags.SPAN_KIND_CLIENT,
                  Tags.LLMOBS_TASK_SPAN_KIND,
                  CLIENT_LIST_TOOLS_SPAN_NAME,
                  null,
                  fallback);
          Map<String, Object> input = new LinkedHashMap<>();
          input.put("cursor", cursor);
          McpDecorator.DECORATE.setInput(spanData.span, input);
          return spanData;
        },
        (spanData, result) -> {
          if (result != null) {
            McpDecorator.DECORATE.setOutput(
                spanData.span, McpSchemaSerializer.serializeListToolsResult(result, adapter));
          }
          return result;
        },
        null);
  }

  public static Mono<McpSchema.CallToolResult> wrapCallTool(
      McpAsyncClient client,
      ContextStore<McpAsyncClient, McpClientState> store,
      McpSchema.CallToolRequest request,
      Mono<McpSchema.CallToolResult> delegate) {
    if (delegate == null) {
      return null;
    }
    return new McpTracedMono<>(
        delegate,
        () -> {
          String toolName =
              request != null && request.name() != null ? request.name() : "unknown_tool";
          McpClientState state = store.get(client);
          McpSpanData fallback =
              state != null && !state.isFinished() ? state.sessionSpanData : null;
          McpSpanData spanData =
              McpDecorator.DECORATE.startSpan(
                  McpCommonTags.CLIENT_TOOL_CALL_OPERATION,
                  Tags.SPAN_KIND_CLIENT,
                  Tags.LLMOBS_TOOL_SPAN_KIND,
                  CLIENT_TOOL_CALL_SPAN_PREFIX + toolName,
                  null,
                  fallback);
          McpDecorator.DECORATE.setLlmObsTag(spanData.span, McpCommonTags.MCP_TOOL_KIND, "client");
          if (state != null) {
            McpDecorator.DECORATE.setLlmObsTag(
                spanData.span, McpCommonTags.MCP_SERVER_NAME, state.getServerName());
          }
          Map<String, Object> args =
              request != null && request.arguments() != null
                  ? request.arguments()
                  : Collections.emptyMap();
          McpDecorator.DECORATE.setInput(spanData.span, args);
          return spanData;
        },
        (spanData, result) -> {
          if (result != null) {
            if (McpSchemaSerializer.isToolError(result)) {
              McpDecorator.DECORATE.setToolError(
                  spanData.span, null, McpSchemaSerializer.getToolErrorMessage(result));
            }
            McpDecorator.DECORATE.setOutput(
                spanData.span, McpSchemaSerializer.serializeClientToolResult(result));
          }
          return result;
        },
        null);
  }

  public static void onClose(
      McpAsyncClient client, ContextStore<McpAsyncClient, McpClientState> store, Throwable err) {
    McpClientState state = store.get(client);
    if (state != null) {
      state.finishSession(err);
    }
  }

  public static Mono<Void> wrapCloseGracefully(
      McpAsyncClient client,
      ContextStore<McpAsyncClient, McpClientState> store,
      Mono<Void> delegate) {
    if (delegate == null) {
      onClose(client, store, null);
      return null;
    }
    return new SessionClosingMono(client, store, delegate);
  }

  @SuppressWarnings("unchecked")
  public static Object injectTraceContext(Object requestParams) {
    if (requestParams == null) {
      return null;
    }
    Map<String, String> headers = McpPropagation.inject();
    if (headers.isEmpty()) {
      return requestParams;
    }
    if (requestParams instanceof McpSchema.CallToolRequest) {
      McpSchema.CallToolRequest req = (McpSchema.CallToolRequest) requestParams;
      Map<String, Object> newMeta = new LinkedHashMap<>();
      if (req.meta() != null) {
        newMeta.putAll(req.meta());
      }
      newMeta.put(McpCommonTags.DD_TRACE_CONTEXT_META_KEY, headers);
      return new McpSchema.CallToolRequest(req.name(), req.arguments(), newMeta);
    }
    if (requestParams instanceof Map<?, ?>) {
      Map<Object, Object> copy = new LinkedHashMap<>((Map<?, ?>) requestParams);
      Object existingMeta = copy.get("_meta");
      Map<Object, Object> newMeta =
          existingMeta instanceof Map<?, ?>
              ? new LinkedHashMap<>((Map<?, ?>) existingMeta)
              : new LinkedHashMap<>();
      newMeta.put(McpCommonTags.DD_TRACE_CONTEXT_META_KEY, headers);
      copy.put("_meta", newMeta);
      return copy;
    }
    return requestParams;
  }

  private static McpClientState getOrStartSession(
      McpAsyncClient client, ContextStore<McpAsyncClient, McpClientState> store) {
    McpClientState existing = store.get(client);
    if (existing != null && !existing.isFinished()) {
      return existing;
    }
    McpSpanData sessionSpanData =
        McpDecorator.DECORATE.startSpan(
            McpCommonTags.CLIENT_SESSION_OPERATION,
            Tags.SPAN_KIND_CLIENT,
            Tags.LLMOBS_WORKFLOW_SPAN_KIND,
            CLIENT_SESSION_SPAN_NAME,
            null,
            null);
    McpClientState state = new McpClientState(sessionSpanData);
    store.put(client, state);
    return state;
  }

  private static final class SessionClosingMono extends Mono<Void> {
    private final McpAsyncClient client;
    private final ContextStore<McpAsyncClient, McpClientState> store;
    private final Mono<Void> delegate;

    private SessionClosingMono(
        McpAsyncClient client,
        ContextStore<McpAsyncClient, McpClientState> store,
        Mono<Void> delegate) {
      this.client = client;
      this.store = store;
      this.delegate = delegate;
    }

    @Override
    public void subscribe(CoreSubscriber<? super Void> actual) {
      delegate.subscribe(
          new CoreSubscriber<Void>() {
            @Override
            public Context currentContext() {
              return actual.currentContext();
            }

            @Override
            public void onSubscribe(Subscription s) {
              actual.onSubscribe(
                  new Subscription() {
                    @Override
                    public void request(long n) {
                      s.request(n);
                    }

                    @Override
                    public void cancel() {
                      try {
                        onClose(client, store, null);
                      } finally {
                        s.cancel();
                      }
                    }
                  });
            }

            @Override
            public void onNext(Void value) {
              actual.onNext(value);
            }

            @Override
            public void onError(Throwable t) {
              onClose(client, store, t);
              actual.onError(t);
            }

            @Override
            public void onComplete() {
              onClose(client, store, null);
              actual.onComplete();
            }
          });
    }
  }
}
