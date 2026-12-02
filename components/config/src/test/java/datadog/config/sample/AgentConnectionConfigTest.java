package datadog.config.sample;

import static datadog.config.sample.AgentConnectionConfig.AGENT_CONNECTION_CONFIG_DESC;
import static datadog.config.test.ConfigAssertions.assertRuntimeKeyAtBuildTime;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import datadog.config.ConfigLifecycleException;
import datadog.config.test.TestConfigs;
import javax.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class AgentConnectionConfigTest {
  @TableTest({
    "scenario | agentUrl           | agentHost | url                | host  ",
    "host     |                    | agent     | http://agent:8126  | agent ",
    "url      | http://intake:9000 |           | http://intake:9000 | intake",
    "both     | http://intake:9000 | agent     | http://intake:9000 | agent "
  })
  void derivesUrlAndHost(
      @Nullable String agentUrl, @Nullable String agentHost, String url, String host) {
    AgentConnectionConfig config =
        TestConfigs.builder()
            .set("DD_TRACE_AGENT_URL", agentUrl)
            .set("DD_AGENT_HOST", agentHost)
            .build()
            .load(AGENT_CONNECTION_CONFIG_DESC);

    assertEquals(url, config.url());
    assertEquals(host, config.host());
    assertEquals(
        "AgentConnectionConfig{DD_TRACE_AGENT_URL="
            + agentUrl
            + ", DD_AGENT_HOST="
            + agentHost
            + "}",
        config.toString());
  }

  @Test
  void creationOverflowsOnDerivedValueCycle() {
    assertThrows(StackOverflowError.class, () -> TestConfigs.create(AGENT_CONNECTION_CONFIG_DESC));
  }

  @Test
  void creationFailsOnNullDerivedValue() {
    NullPointerException exception =
        assertThrows(
            NullPointerException.class,
            () ->
                TestConfigs.create(
                    AGENT_CONNECTION_CONFIG_DESC,
                    "DD_TRACE_AGENT_URL",
                    "unix:///var/run/datadog/apm.socket"));
    assertEquals(
        "AgentConnectionConfig.host() returned null but is not annotated @Nullable",
        exception.getMessage());
  }

  @Test
  void buildTimeGroupFailsOnAccessOnly() {
    AgentConnectionConfig config =
        TestConfigs.builder().buildTime().build().load(AGENT_CONNECTION_CONFIG_DESC);

    assertInstanceOf(AgentConnectionConfigBuildTimeImpl.class, config);
    assertEquals("AgentConnectionConfig{}", config.toString());
    assertRuntimeKeyAtBuildTime(
        "AgentConnectionConfig.configuredUrl()",
        "DD_TRACE_AGENT_URL",
        () -> AgentConnectionConfigDescriptor.INSTANCE.readDerivedValues(config));
    assertThrows(ConfigLifecycleException.class, config::host);
    assertThrows(ConfigLifecycleException.class, config::configuredHost);
  }
}
