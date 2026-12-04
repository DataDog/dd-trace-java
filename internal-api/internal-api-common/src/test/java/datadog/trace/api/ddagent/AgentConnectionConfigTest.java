package datadog.trace.api.ddagent;

import static datadog.config.test.ConfigAssertions.assertRuntimeKeyAtBuildTime;
import static datadog.trace.api.ddagent.AgentConnectionConfig.AGENT_CONNECTION_CONFIG_DESC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.test.TestConfigs;
import javax.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class AgentConnectionConfigTest {
  @Test
  void readsDeclaredDefaults() {
    AgentConnectionConfig config = TestConfigs.create(AGENT_CONNECTION_CONFIG_DESC);

    assertEquals("localhost", config.host());
    assertEquals(8126, config.port());
    assertEquals("http://localhost:8126", config.url());
    assertNull(config.unixDomainSocket());
    assertNull(config.namedPipe());
    assertEquals(10, config.timeout());
    assertTrue(config.configuredUsingDefault());
  }

  @Test
  void readsConfiguredValues() {
    AgentConnectionConfig config =
        TestConfigs.create(
            AGENT_CONNECTION_CONFIG_DESC,
            "DD_AGENT_HOST",
            "agent.example",
            "DD_TRACE_AGENT_PORT",
            "9126",
            "DD_TRACE_AGENT_UNIX_DOMAIN_SOCKET",
            "/var/run/apm.socket",
            "DD_TRACE_PIPE_NAME",
            "apm-pipe",
            "DD_TRACE_AGENT_TIMEOUT",
            "5");

    assertEquals("agent.example", config.host());
    assertEquals(9126, config.port());
    assertEquals("http://agent.example:9126", config.url());
    assertEquals("/var/run/apm.socket", config.unixDomainSocket());
    assertEquals("apm-pipe", config.namedPipe());
    assertEquals(5, config.timeout());
    assertFalse(config.configuredUsingDefault());
    assertEquals(
        "AgentConnectionConfig{DD_TRACE_AGENT_URL=, DD_AGENT_HOST=agent.example, "
            + "DD_TRACE_AGENT_PORT=9126, DD_TRACE_AGENT_UNIX_DOMAIN_SOCKET=/var/run/apm.socket, "
            + "DD_TRACE_PIPE_NAME=apm-pipe, DD_TRACE_AGENT_TIMEOUT=5}",
        config.toString());
  }

  @TableTest({
    "scenario            | url                        | host    | port | expectedHost | expectedPort | expectedUrl                | expectedSocket     ",
    "host and port       |                            | example | 9126 | example      | 9126         | http://example:9126        |                    ",
    "host only           |                            | example |      | example      | 8126         | http://example:8126        |                    ",
    "port only           |                            |         | 9126 | localhost    | 9126         | http://localhost:9126      |                    ",
    "IPv6 host           |                            | ::1     |      | ::1          | 8126         | http://[::1]:8126          |                    ",
    "bracketed IPv6 host |                            | '[::1]' | 9126 | ::1          | 9126         | http://[::1]:9126          |                    ",
    "URL                 | http://example:9126        | other   | 1    | example      | 9126         | http://example:9126        |                    ",
    "IPv6 URL            | 'http://[::1]:9126'        | other   | 1    | ::1          | 9126         | 'http://[::1]:9126'        |                    ",
    "URL without port    | http://example             | other   | 9126 | example      | 9126         | http://example:9126        |                    ",
    "URL without host    | http:///path               | other   | 9126 | other        | 9126         | http://other:9126          |                    ",
    "unix URL            | unix:///var/run/apm.socket | other   | 9126 | localhost    | 8126         | unix:///var/run/apm.socket | /var/run/apm.socket",
    "opaque unix URL     | unix:apm.socket            | other   | 9126 | other        | 9126         | http://other:9126          |                    ",
    "invalid URL         | 'http://exa mple:9126'     | other   | 9126 | other        | 9126         | http://other:9126          |                    ",
    "blank values        | ' '                        | ' '     | ' '  | ' '          | 8126         | 'http:// :8126'            |                    ",
    "empty values        | ''                         | ''      | ''   | localhost    | 8126         | http://localhost:8126      |                    "
  })
  void resolvesTheAgentLocation(
      @Nullable String url,
      @Nullable String host,
      @Nullable String port,
      String expectedHost,
      int expectedPort,
      String expectedUrl,
      @Nullable String expectedSocket) {
    AgentConnectionConfig config =
        TestConfigs.create(
            AGENT_CONNECTION_CONFIG_DESC,
            "DD_TRACE_AGENT_URL",
            url,
            "DD_AGENT_HOST",
            host,
            "DD_TRACE_AGENT_PORT",
            port);

    assertEquals(expectedHost, config.host());
    assertEquals(expectedPort, config.port());
    assertEquals(expectedUrl, config.url());
    assertEquals(expectedSocket, config.unixDomainSocket());
  }

  @TableTest({
    "scenario     | url                        | socket                 | expected           ",
    "path         |                            | /tmp/apm.socket        | /tmp/apm.socket    ",
    "unix URL     |                            | unix:///tmp/apm.socket | /tmp/apm.socket    ",
    "from the URL | unix:///var/run/apm.socket | /tmp/apm.socket        | /var/run/apm.socket",
    "http URL     | http://example:9126        | /tmp/apm.socket        | /tmp/apm.socket    "
  })
  void readsTheUnixDomainSocket(@Nullable String url, String socket, String expected) {
    AgentConnectionConfig config =
        TestConfigs.create(
            AGENT_CONNECTION_CONFIG_DESC,
            "DD_TRACE_AGENT_URL",
            url,
            "DD_TRACE_AGENT_UNIX_DOMAIN_SOCKET",
            socket);

    assertEquals(expected, config.unixDomainSocket());
  }

  @TableTest({
    "scenario     | port | legacyPort | expected",
    "name         | 9126 |            | 9126    ",
    "alias        |      | 9127       | 9127    ",
    "name first   | 9126 | 9127       | 9126    ",
    "invalid name | oops | 9127       | 8126    ",
    "neither      |      |            | 8126    "
  })
  void readsThePortAlias(@Nullable String port, @Nullable String legacyPort, int expected) {
    AgentConnectionConfig config =
        TestConfigs.create(
            AGENT_CONNECTION_CONFIG_DESC, "DD_TRACE_AGENT_PORT", port, "DD_AGENT_PORT", legacyPort);

    assertEquals(expected, config.port());
  }

  @TableTest({
    "scenario     | url                    | host      | port | socket          | pipe | expected",
    "nothing      |                        |           |      |                 |      | true    ",
    "default host |                        | localhost |      |                 |      | false   ",
    "port         |                        |           | 8126 |                 |      | false   ",
    "socket       |                        |           |      | /tmp/apm.socket |      | false   ",
    "named pipe   |                        |           |      |                 | pipe | false   ",
    "URL          | http://localhost:8126  |           |      |                 |      | false   ",
    "unix URL     | unix:///tmp/apm.socket |           |      |                 |      | false   ",
    "invalid URL  | 'http://exa mple'      |           |      |                 |      | true    "
  })
  void detectsTheDefaultLocation(
      @Nullable String url,
      @Nullable String host,
      @Nullable String port,
      @Nullable String socket,
      @Nullable String pipe,
      boolean expected) {
    AgentConnectionConfig config =
        TestConfigs.create(
            AGENT_CONNECTION_CONFIG_DESC,
            "DD_TRACE_AGENT_URL",
            url,
            "DD_AGENT_HOST",
            host,
            "DD_TRACE_AGENT_PORT",
            port,
            "DD_TRACE_AGENT_UNIX_DOMAIN_SOCKET",
            socket,
            "DD_TRACE_PIPE_NAME",
            pipe);

    assertEquals(expected, config.configuredUsingDefault());
  }

  @Test
  void holdsOnlyRuntimeSettings() {
    AgentConnectionConfig config =
        TestConfigs.builder()
            .set("DD_AGENT_HOST", "agent.example")
            .buildTime()
            .build()
            .load(AGENT_CONNECTION_CONFIG_DESC);

    assertEquals("AgentConnectionConfig{}", config.toString());
    assertRuntimeKeyAtBuildTime(
        "AgentConnectionConfig.configuredUrl()", "DD_TRACE_AGENT_URL", config::url);
    assertRuntimeKeyAtBuildTime(
        "AgentConnectionConfig.configuredHost()", "DD_AGENT_HOST", config::configuredHost);
    assertRuntimeKeyAtBuildTime(
        "AgentConnectionConfig.configuredPort()", "DD_TRACE_AGENT_PORT", config::configuredPort);
    assertRuntimeKeyAtBuildTime(
        "AgentConnectionConfig.configuredUnixDomainSocket()",
        "DD_TRACE_AGENT_UNIX_DOMAIN_SOCKET",
        config::configuredUnixDomainSocket);
    assertRuntimeKeyAtBuildTime(
        "AgentConnectionConfig.namedPipe()", "DD_TRACE_PIPE_NAME", config::namedPipe);
    assertRuntimeKeyAtBuildTime(
        "AgentConnectionConfig.timeout()", "DD_TRACE_AGENT_TIMEOUT", config::timeout);
  }
}
