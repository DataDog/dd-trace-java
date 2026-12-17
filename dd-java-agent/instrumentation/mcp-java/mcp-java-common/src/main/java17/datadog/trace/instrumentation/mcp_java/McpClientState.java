package datadog.trace.instrumentation.mcp_java;

import java.util.concurrent.atomic.AtomicBoolean;

public final class McpClientState {
  public final McpSpanData sessionSpanData;
  private final AtomicBoolean finished = new AtomicBoolean(false);
  private volatile String serverName = "";
  private volatile String serverVersion = "";
  private volatile String serverTitle = "";

  public McpClientState(McpSpanData sessionSpanData) {
    this.sessionSpanData = sessionSpanData;
  }

  public void updateServerInfo(String name, String version, String title) {
    this.serverName = name != null ? name : "";
    this.serverVersion = version != null ? version : "";
    this.serverTitle = title != null ? title : "";
    McpDecorator.DECORATE.setLlmObsTag(
        sessionSpanData.span, McpCommonTags.MCP_SERVER_NAME, this.serverName);
    McpDecorator.DECORATE.setLlmObsTag(
        sessionSpanData.span, McpCommonTags.MCP_SERVER_VERSION, this.serverVersion);
    McpDecorator.DECORATE.setLlmObsTag(
        sessionSpanData.span, McpCommonTags.MCP_SERVER_TITLE, this.serverTitle);
  }

  public String getServerName() {
    return serverName;
  }

  public String getServerVersion() {
    return serverVersion;
  }

  public String getServerTitle() {
    return serverTitle;
  }

  public boolean finishSession(Throwable err) {
    if (finished.compareAndSet(false, true)) {
      McpDecorator.DECORATE.finishSpan(sessionSpanData, err);
      return true;
    }
    return false;
  }

  public boolean isFinished() {
    return finished.get();
  }
}
