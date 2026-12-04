package datadog.trace.api;

import static datadog.trace.api.config.TracerConfig.AGENT_HOST;
import static datadog.trace.api.config.TracerConfig.AGENT_NAMED_PIPE;
import static datadog.trace.api.config.TracerConfig.AGENT_TIMEOUT;
import static datadog.trace.api.config.TracerConfig.AGENT_UNIX_DOMAIN_SOCKET;
import static datadog.trace.api.config.TracerConfig.TRACE_AGENT_PORT;
import static datadog.trace.api.config.TracerConfig.TRACE_AGENT_URL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** Tests that {@link Config} delegates to the Agent connection config group. */
@ExtendWith(WithConfigExtension.class)
@SuppressWarnings("deprecation")
class ConfigAgentConnectionTest {
  @Test
  @WithConfig(key = AGENT_HOST, value = "agent.example")
  @WithConfig(key = "AGENT_PORT", value = "9126", env = true)
  @WithConfig(key = AGENT_UNIX_DOMAIN_SOCKET, value = "unix:///tmp/apm.socket")
  @WithConfig(key = AGENT_NAMED_PIPE, value = "apm-pipe")
  @WithConfig(key = AGENT_TIMEOUT, value = "5")
  void readsSettingsFromTheGroup() {
    Config config = Config.get();

    assertEquals("agent.example", config.getAgentHost());
    assertEquals(9126, config.getAgentPort());
    assertEquals("http://agent.example:9126", config.getAgentUrl());
    assertEquals("/tmp/apm.socket", config.getAgentUnixDomainSocket());
    assertEquals("apm-pipe", config.getAgentNamedPipe());
    assertEquals(5, config.getAgentTimeout());
    assertFalse(config.isAgentConfiguredUsingDefault());
    assertEquals("http://agent.example:9126/profiling/v1/input", config.getFinalProfilingUrl());
  }

  @Test
  @WithConfig(key = TRACE_AGENT_URL, value = "unix:///var/run/apm.socket")
  void readsTheUnixUrlFromTheGroup() {
    Config config = Config.get();

    assertEquals("unix:///var/run/apm.socket", config.getAgentUrl());
    assertEquals("/var/run/apm.socket", config.getAgentUnixDomainSocket());
    assertEquals("http://localhost:8126/profiling/v1/input", config.getFinalProfilingUrl());
  }

  @Test
  void readsTheAgentLocationOfPropertiesOverride() {
    Properties properties = new Properties();
    properties.setProperty(TRACE_AGENT_URL, "http://[::1]:9126");
    properties.setProperty(TRACE_AGENT_PORT, "1");

    Config config = Config.get(properties);

    assertEquals("::1", config.getAgentHost());
    assertEquals(9126, config.getAgentPort());
    assertEquals("http://[::1]:9126", config.getAgentUrl());
  }
}
