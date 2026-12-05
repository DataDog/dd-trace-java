package datadog.communication.http;

import static datadog.communication.http.OkHttpUtils.parseAgentUrl;
import static datadog.trace.api.config.TracerConfig.TRACE_AGENT_URL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import datadog.trace.api.Config;
import java.util.Properties;
import okhttp3.HttpUrl;
import org.tabletest.junit.TableTest;

class OkHttpUtilsParseAgentUrlTest {

  // spotless:off
  @TableTest({
    "Scenario                 | agentUrl                           | expectedResolvedInfo             ",
    "standard url             | http://dd-agent:8126               | http://dd-agent:8126/info        ",
    "trailing slash           | http://dd-agent:8126/              | http://dd-agent:8126/info        ",
    "path prefix with slash   | http://dd-agent:8126/prefix/       | http://dd-agent:8126/prefix/info ",
    "path prefix no slash     | http://dd-agent:8126/prefix        | http://dd-agent:8126/prefix/info ",
    "https path prefix        | https://dd-agent:8126/prefix/      | https://dd-agent:8126/prefix/info",
    "unix domain socket       | unix:///var/run/datadog/apm.socket | http://localhost:8126/info       "
  })
  // spotless:on
  void resolvesRelativeEndpointsAgainstParsedAgentUrl(
      String agentUrl, String expectedResolvedInfo) {
    Properties properties = new Properties();
    properties.setProperty(TRACE_AGENT_URL, agentUrl);
    Config config = Config.get(properties);

    HttpUrl parsed = parseAgentUrl(config);

    assertNotNull(parsed);
    assertEquals(expectedResolvedInfo, parsed.resolve("info").toString());
  }
}
