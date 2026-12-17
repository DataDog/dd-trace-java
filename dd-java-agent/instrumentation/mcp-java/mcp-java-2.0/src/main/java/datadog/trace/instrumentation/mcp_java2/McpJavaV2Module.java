package datadog.trace.instrumentation.mcp_java2;

import static java.util.Collections.singletonMap;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

@AutoService(InstrumenterModule.class)
public class McpJavaV2Module extends InstrumenterModule.Tracing {
  public McpJavaV2Module() {
    super("mcp-java", "mcp");
  }

  @Override
  public Map<String, String> contextStore() {
    return singletonMap(
        "io.modelcontextprotocol.client.McpAsyncClient",
        "datadog.trace.instrumentation.mcp_java.McpClientState");
  }

  @Override
  public List<Instrumenter> typeInstrumentations() {
    return Arrays.asList(
        new McpAsyncClientInstrumentation(), new McpClientSessionInstrumentation());
  }
}
