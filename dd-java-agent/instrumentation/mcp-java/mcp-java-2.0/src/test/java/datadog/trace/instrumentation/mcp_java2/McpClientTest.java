package datadog.trace.instrumentation.mcp_java2;

import static datadog.trace.api.config.LlmObsConfig.LLMOBS_ENABLED;
import static datadog.trace.api.config.LlmObsConfig.MCP_DISTRIBUTED_TRACING;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.api.DDTags;
import datadog.trace.api.llmobs.GenAiApmTags;
import datadog.trace.core.DDSpan;
import datadog.trace.test.junit.utils.config.WithConfig;
import io.modelcontextprotocol.client.McpAsyncClient;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

class McpClientTest extends AbstractInstrumentationTest {

  @Test
  @WithConfig(key = LLMOBS_ENABLED, value = "true")
  void syncClientLifecycleAndDistributedTraceInjection() throws Exception {
    FakeMcpTransport transport = new FakeMcpTransport();
    McpSyncClient client = McpClient.sync(transport).build();

    McpSchema.InitializeResult init = client.initialize();
    assertEquals("test-mcp-server", init.serverInfo().name());

    McpSchema.ListToolsResult tools = client.listTools();
    assertEquals(2, tools.tools().size());

    Map<String, Object> args = new LinkedHashMap<>();
    args.put("query", "hello");
    McpSchema.CallToolResult okResult =
        client.callTool(new McpSchema.CallToolRequest("echo", args));
    assertFalse(Boolean.TRUE.equals(okResult.isError()));

    McpSchema.CallToolResult errResult =
        client.callTool(new McpSchema.CallToolRequest("fail_tool", Collections.emptyMap()));
    assertTrue(Boolean.TRUE.equals(errResult.isError()));

    assertThrows(
        RuntimeException.class,
        () -> client.callTool(new McpSchema.CallToolRequest("boom", Collections.emptyMap())));

    client.close();

    writer.waitForTraces(1);
    List<DDSpan> trace = writer.get(0);

    DDSpan sessionSpan = findSpanByOperation(trace, "mcp.client.session");
    assertNotNull(sessionSpan);
    assertEquals("workflow", sessionSpan.getTag("_ml_obs_tag.span.kind"));
    assertEquals("MCP Client Session", sessionSpan.getTag("_ml_obs_tag.name"));
    assertEquals("test-mcp-server", sessionSpan.getTag("_ml_obs_tag.mcp_server_name"));
    assertEquals("2.0.0", sessionSpan.getTag("_ml_obs_tag.mcp_server_version"));
    assertEquals("Test Server Title", sessionSpan.getTag("_ml_obs_tag.mcp_server_title"));
    assertEquals("workflow", sessionSpan.getTag(GenAiApmTags.OPERATION_NAME));

    DDSpan initSpan = findSpanByOperation(trace, "mcp.client.initialize");
    assertNotNull(initSpan);
    assertEquals("task", initSpan.getTag("_ml_obs_tag.span.kind"));
    assertEquals("MCP Client Initialize", initSpan.getTag("_ml_obs_tag.name"));
    assertEquals(String.valueOf(sessionSpan.getSpanId()), initSpan.getTag("_ml_obs_tag.parent_id"));
    assertTrue(String.valueOf(initSpan.getTag("_ml_obs_tag.output")).contains("test-mcp-server"));

    List<DDSpan> listToolsSpans = findSpansByOperation(trace, "mcp.client.list_tools");
    assertEquals(2, listToolsSpans.size());
    listToolsSpans.sort((a, b) -> Long.compare(a.getStartTimeNano(), b.getStartTimeNano()));
    assertEquals("MCP Client list Tools", listToolsSpans.get(0).getTag("_ml_obs_tag.name"));
    assertEquals("{\"cursor\":null}", listToolsSpans.get(0).getTag("_ml_obs_tag.input"));
    assertEquals("{\"cursor\":\"page-2\"}", listToolsSpans.get(1).getTag("_ml_obs_tag.input"));
    assertTrue(String.valueOf(listToolsSpans.get(0).getTag("_ml_obs_tag.output")).contains("echo"));

    List<DDSpan> toolSpans = findSpansByOperation(trace, "mcp.client.call_tool");
    assertEquals(3, toolSpans.size());

    DDSpan echoSpan = findSpanByLlmObsName(toolSpans, "MCP Client Tool Call: echo");
    assertNotNull(echoSpan);
    assertEquals("tool", echoSpan.getTag("_ml_obs_tag.span.kind"));
    assertEquals("client", echoSpan.getTag("_ml_obs_tag.mcp_tool_kind"));
    assertEquals("test-mcp-server", echoSpan.getTag("_ml_obs_tag.mcp_server_name"));
    assertEquals("{\"query\":\"hello\"}", echoSpan.getTag("_ml_obs_tag.input"));
    String echoOut = String.valueOf(echoSpan.getTag("_ml_obs_tag.output"));
    assertTrue(echoOut.contains("\"text\":\"echo:hello\""));
    assertTrue(echoOut.contains("\"isError\":false"));
    assertFalse(echoSpan.isError());

    DDSpan failSpan = findSpanByLlmObsName(toolSpans, "MCP Client Tool Call: fail_tool");
    assertNotNull(failSpan);
    assertTrue(failSpan.isError());
    assertEquals("tool failed cleanly", failSpan.getTag(DDTags.ERROR_MSG));
    assertEquals(1, failSpan.getTag("_ml_obs_tag.error"));

    DDSpan boomSpan = findSpanByLlmObsName(toolSpans, "MCP Client Tool Call: boom");
    assertNotNull(boomSpan);
    assertTrue(boomSpan.isError());

    McpSchema.JSONRPCRequest echoReq = transport.findToolCallRequest("echo");
    assertNotNull(echoReq);
    McpSchema.CallToolRequest callParams = (McpSchema.CallToolRequest) echoReq.params();
    assertNotNull(callParams.meta());
    Object traceCtxObj = callParams.meta().get("_dd_trace_context");
    assertTrue(traceCtxObj instanceof Map<?, ?>);
    Map<?, ?> traceCtx = (Map<?, ?>) traceCtxObj;
    assertFalse(traceCtx.isEmpty());
  }

  @Test
  @WithConfig(key = LLMOBS_ENABLED, value = "true")
  void asyncClientCloseGracefullyFinishesSession() throws Exception {
    FakeMcpTransport transport = new FakeMcpTransport();
    McpAsyncClient client = McpClient.async(transport).build();

    client.initialize().block();
    client
        .callTool(new McpSchema.CallToolRequest("echo", Collections.singletonMap("query", "async")))
        .block();
    client.closeGracefully().block();

    writer.waitForTraces(1);
    List<DDSpan> trace = writer.get(0);
    assertNotNull(findSpanByOperation(trace, "mcp.client.session"));
    assertNotNull(findSpanByOperation(trace, "mcp.client.initialize"));
    assertNotNull(findSpanByOperation(trace, "mcp.client.call_tool"));
  }

  @Test
  @WithConfig(key = LLMOBS_ENABLED, value = "true")
  @WithConfig(key = MCP_DISTRIBUTED_TRACING, value = "false")
  void distributedTracingDisabledSkipsTraceContextInjection() throws Exception {
    FakeMcpTransport transport = new FakeMcpTransport();
    McpSyncClient client = McpClient.sync(transport).build();

    client.initialize();
    client.callTool(new McpSchema.CallToolRequest("echo", Collections.emptyMap()));
    client.close();

    writer.waitForTraces(1);
    McpSchema.JSONRPCRequest echoReq = transport.findToolCallRequest("echo");
    assertNotNull(echoReq);
    McpSchema.CallToolRequest callParams = (McpSchema.CallToolRequest) echoReq.params();
    assertTrue(callParams.meta() == null || !callParams.meta().containsKey("_dd_trace_context"));
  }

  @Test
  @WithConfig(key = LLMOBS_ENABLED, value = "false")
  void llmObsDisabledStillReportsToolError() throws Exception {
    FakeMcpTransport transport = new FakeMcpTransport();
    McpSyncClient client = McpClient.sync(transport).build();

    client.initialize();
    client.callTool(new McpSchema.CallToolRequest("fail_tool", Collections.emptyMap()));
    client.close();

    writer.waitForTraces(1);
    List<DDSpan> trace = writer.get(0);
    DDSpan toolSpan = findSpanByOperation(trace, "mcp.client.call_tool");
    assertNotNull(toolSpan);
    assertTrue(toolSpan.isError());
    assertEquals("tool failed cleanly", toolSpan.getTag(DDTags.ERROR_MSG));
    assertNull(toolSpan.getTag("_ml_obs_tag.span.kind"));
    assertEquals("tool", toolSpan.getTag(GenAiApmTags.OPERATION_NAME));
  }

  private static DDSpan findSpanByOperation(List<DDSpan> trace, String operation) {
    for (DDSpan span : trace) {
      if (operation.equals(span.getOperationName().toString())) {
        return span;
      }
    }
    return null;
  }

  private static List<DDSpan> findSpansByOperation(List<DDSpan> trace, String operation) {
    List<DDSpan> spans = new ArrayList<>();
    for (DDSpan span : trace) {
      if (operation.equals(span.getOperationName().toString())) {
        spans.add(span);
      }
    }
    return spans;
  }

  private static DDSpan findSpanByLlmObsName(List<DDSpan> spans, String name) {
    for (DDSpan span : spans) {
      if (name.equals(span.getTag("_ml_obs_tag.name"))) {
        return span;
      }
    }
    return null;
  }

  private static final class FakeMcpTransport implements McpClientTransport {
    private final McpJsonMapper mapper = McpJsonDefaults.getMapper();
    private final List<McpSchema.JSONRPCRequest> sentRequests = new CopyOnWriteArrayList<>();
    private Function<Mono<McpSchema.JSONRPCMessage>, Mono<McpSchema.JSONRPCMessage>> handler;

    @Override
    public Mono<Void> connect(
        Function<Mono<McpSchema.JSONRPCMessage>, Mono<McpSchema.JSONRPCMessage>> handler) {
      this.handler = handler;
      return Mono.empty();
    }

    @Override
    public Mono<Void> sendMessage(McpSchema.JSONRPCMessage message) {
      if (!(message instanceof McpSchema.JSONRPCRequest)) {
        return Mono.empty();
      }
      McpSchema.JSONRPCRequest req = (McpSchema.JSONRPCRequest) message;
      sentRequests.add(req);
      McpSchema.JSONRPCResponse response = handleRequest(req);
      return handler.apply(Mono.just(response)).then();
    }

    private McpSchema.JSONRPCResponse handleRequest(McpSchema.JSONRPCRequest req) {
      switch (req.method()) {
        case McpSchema.METHOD_INITIALIZE:
          String version =
              req.params() instanceof McpSchema.InitializeRequest
                  ? ((McpSchema.InitializeRequest) req.params()).protocolVersion()
                  : "2025-06-18";
          return new McpSchema.JSONRPCResponse(
              McpSchema.JSONRPC_VERSION,
              req.id(),
              new McpSchema.InitializeResult(
                  version,
                  McpSchema.ServerCapabilities.builder().tools(false).build(),
                  new McpSchema.Implementation("test-mcp-server", "Test Server Title", "2.0.0"),
                  "hello"),
              null);
        case McpSchema.METHOD_TOOLS_LIST:
          String cursor = null;
          if (req.params() instanceof McpSchema.PaginatedRequest) {
            cursor = ((McpSchema.PaginatedRequest) req.params()).cursor();
          }
          Map<String, Object> schema = new LinkedHashMap<>();
          schema.put("type", "object");
          schema.put("properties", Collections.emptyMap());
          if (cursor == null) {
            McpSchema.Tool t1 =
                new McpSchema.Tool("echo", null, "Echo input", schema, null, null, null, null);
            return new McpSchema.JSONRPCResponse(
                McpSchema.JSONRPC_VERSION,
                req.id(),
                new McpSchema.ListToolsResult(Collections.singletonList(t1), "page-2"),
                null);
          }
          McpSchema.Tool t2 =
              new McpSchema.Tool("fail_tool", null, "Fail tool", schema, null, null, null, null);
          return new McpSchema.JSONRPCResponse(
              McpSchema.JSONRPC_VERSION,
              req.id(),
              new McpSchema.ListToolsResult(Collections.singletonList(t2), null),
              null);
        case McpSchema.METHOD_TOOLS_CALL:
          McpSchema.CallToolRequest call = (McpSchema.CallToolRequest) req.params();
          if ("boom".equals(call.name())) {
            return new McpSchema.JSONRPCResponse(
                McpSchema.JSONRPC_VERSION,
                req.id(),
                null,
                new McpSchema.JSONRPCResponse.JSONRPCError(-32000, "kaboom", null));
          }
          if ("fail_tool".equals(call.name())) {
            return new McpSchema.JSONRPCResponse(
                McpSchema.JSONRPC_VERSION,
                req.id(),
                new McpSchema.CallToolResult(
                    Collections.singletonList(new McpSchema.TextContent("tool failed cleanly")),
                    true,
                    null,
                    null),
                null);
          }
          Object query = call.arguments() != null ? call.arguments().get("query") : "";
          return new McpSchema.JSONRPCResponse(
              McpSchema.JSONRPC_VERSION,
              req.id(),
              new McpSchema.CallToolResult(
                  Collections.singletonList(new McpSchema.TextContent("echo:" + query)),
                  false,
                  null,
                  null),
              null);
        default:
          return new McpSchema.JSONRPCResponse(
              McpSchema.JSONRPC_VERSION, req.id(), Collections.emptyMap(), null);
      }
    }

    McpSchema.JSONRPCRequest findToolCallRequest(String toolName) {
      for (McpSchema.JSONRPCRequest req : sentRequests) {
        if (McpSchema.METHOD_TOOLS_CALL.equals(req.method())
            && req.params() instanceof McpSchema.CallToolRequest
            && toolName.equals(((McpSchema.CallToolRequest) req.params()).name())) {
          return req;
        }
      }
      return null;
    }

    @Override
    public <T> T unmarshalFrom(Object data, TypeRef<T> typeRef) {
      return mapper.convertValue(data, typeRef);
    }

    @Override
    public Mono<Void> closeGracefully() {
      return Mono.empty();
    }
  }
}
