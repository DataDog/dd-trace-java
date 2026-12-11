package datadog.trace.api;

import static datadog.trace.api.ConfigDefaults.DEFAULT_AGENT_HOST;
import static datadog.trace.test.junit.utils.config.WithConfigExtension.injectSysConfig;
import static datadog.trace.util.ConfigStrings.toCanonicalEnvVar;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import datadog.config.ConfigOrigin;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.tabletest.junit.TableTest;

/**
 * StatsD endpoint resolution with {@code DD_DOGSTATSD_URL}. Uses environment variables because that
 * is how the Admission Controller configures pods, and because environment lookups also resolve
 * registry aliases.
 */
@ExtendWith(WithConfigExtension.class)
class ConfigDogStatsDUrlTest {

  private static final String CSI_DOGSTATSD_URL = "unix:///var/run/datadog/dsd/dsd.socket";

  private static void env(String name, String value) {
    WithConfigExtension.injectEnvConfig(name, value, false);
  }

  private static void assertStatsd(String expectedHost, Integer expectedPort) {
    assertEquals(expectedHost, Config.get().getJmxFetchStatsdHost());
    assertEquals(expectedPort, Config.get().getJmxFetchStatsdPort());
  }

  @TableTest({
    "scenario                 | url                                    | expectedHost                           | expectedPort",
    "CSI injected socket      | unix:///var/run/datadog/dsd/dsd.socket | unix:///var/run/datadog/dsd/dsd.socket |             ",
    "highest valid UDP port   | udp://127.0.0.1:65535                  | 127.0.0.1                              | 65535       ",
    "decoded Unix socket path | unix:///tmp/dsd%20socket               | unix:///tmp/dsd socket                 |             ",
    "UDP trailing slash       | udp://127.0.0.1:8125/                  | 127.0.0.1                              | 8125        ",
    "explicit UDP port        | udp://10.0.0.5:8126                    | 10.0.0.5                               | 8126        ",
    "IPv6 default UDP port    | udp://[::1]                            | ::1                                    | 8125        ",
    "documented HTTP default  | http://localhost:8125                  | localhost                              | 8125        ",
    "scoped IPv6 UDP host     | udp://[fe80::1%25eth0]:8125            | fe80::1%eth0                           | 8125        ",
    "scoped IPv6 HTTP host    | http://[fe80::1%25eth0]:8125           | fe80::1%eth0                           | 8125        "
  })
  void urlResolvesStatsdEndpoint(String url, String expectedHost, Integer expectedPort) {
    env("DD_DOGSTATSD_URL", url);

    assertStatsd(expectedHost, expectedPort);
  }

  @Test
  void urlTakesPrecedenceOverDogStatsDPort() {
    env("DD_DOGSTATSD_URL", CSI_DOGSTATSD_URL);
    env("DD_DOGSTATSD_PORT", "8125");

    assertStatsd(CSI_DOGSTATSD_URL, null);
  }

  @Test
  void urlTakesPrecedenceOverDogStatsDHost() {
    env("DD_DOGSTATSD_URL", CSI_DOGSTATSD_URL);
    env("DD_DOGSTATSD_HOST", "10.0.0.9");

    assertStatsd(CSI_DOGSTATSD_URL, null);
  }

  @Test
  void jmxFetchWorkaroundTakesPrecedenceOverUrl() {
    env("DD_DOGSTATSD_URL", CSI_DOGSTATSD_URL);
    env("DD_JMXFETCH_STATSD_HOST", "unix:///custom/dsd.socket");
    env("DD_JMXFETCH_STATSD_PORT", "0");

    assertStatsd("unix:///custom/dsd.socket", 0);
  }

  @Test
  void jmxFetchPortTakesPrecedenceOverUrl() {
    env("DD_DOGSTATSD_URL", CSI_DOGSTATSD_URL);
    env("DD_JMXFETCH_STATSD_PORT", "9125");

    assertStatsd(DEFAULT_AGENT_HOST, 9125);
  }

  @Test
  void hostipModeLeavesHostForAutoDetection() {
    env("DD_AGENT_HOST", "10.0.0.7");

    assertStatsd(null, null);
  }

  @Test
  void withoutUrlDogStatsDHostAndPortAreUsed() {
    env("DD_DOGSTATSD_HOST", "10.0.0.9");
    env("DD_DOGSTATSD_PORT", "9125");

    assertStatsd("10.0.0.9", 9125);
  }

  @Test
  void withoutUrlDogStatsDPortDefaultsHostToAgentHost() {
    env("DD_AGENT_HOST", "10.0.0.7");
    env("DD_DOGSTATSD_PORT", "9125");

    assertStatsd("10.0.0.7", 9125);
  }

  @Test
  void withoutUrlSourcePrecedenceIsKeptForHost() {
    // system properties outrank env: -Ddd.dogstatsd.host wins over env DD_JMXFETCH_STATSD_HOST,
    // as it did before DD_DOGSTATSD_URL support
    env("DD_JMXFETCH_STATSD_HOST", "10.0.0.6");
    injectSysConfig("dd.dogstatsd.host", "10.0.0.5", false);

    assertStatsd("10.0.0.5", null);
  }

  @Test
  void withoutUrlSourcePrecedenceIsKeptForPort() {
    env("DD_JMXFETCH_STATSD_PORT", "9126");
    injectSysConfig("dd.dogstatsd.port", "9125", false);

    assertStatsd(DEFAULT_AGENT_HOST, 9125);
  }

  @ParameterizedTest
  @NullSource
  @ValueSource(strings = CSI_DOGSTATSD_URL)
  void jmxFetchPortTelemetryPreservesSourcePrecedence(String url) {
    if (url != null) {
      env("DD_DOGSTATSD_URL", url);
    }
    env("DD_JMXFETCH_STATSD_PORT", "9126");
    ConfigCollector.get().collect();
    injectSysConfig("dd.dogstatsd.port", "9125", false);

    assertStatsd(DEFAULT_AGENT_HOST, 9125);
    Map<ConfigOrigin, Map<String, ConfigSetting>> settings = ConfigCollector.get().collect();
    ConfigSetting jvmPort =
        settings.get(ConfigOrigin.JVM_PROP).get(toCanonicalEnvVar("jmxfetch.statsd.port"));
    ConfigSetting envPort =
        settings.get(ConfigOrigin.ENV).get(toCanonicalEnvVar("jmxfetch.statsd.port"));
    assertEquals("9125", jvmPort.stringValue());
    assertEquals("9126", envPort.stringValue());
    assertTrue(
        jvmPort.seqId > envPort.seqId, "The effective port must have higher telemetry priority");
  }

  @Test
  void portOnlyJmxFetchOverrideRecordsResolvedDefaultHostInTelemetry() {
    // config telemetry keeps the first default recorded for a key, so the resolved default host
    // (the agent host) must be recorded before any other lookup of the JMXFetch host key
    ConfigCollector.get().collect();
    env("DD_JMXFETCH_STATSD_PORT", "9125");

    ConfigSetting defaultHost =
        ConfigCollector.get()
            .collect()
            .get(ConfigOrigin.DEFAULT)
            .get(toCanonicalEnvVar("jmxfetch.statsd.host"));
    assertEquals(DEFAULT_AGENT_HOST, defaultHost.stringValue());
    assertStatsd(DEFAULT_AGENT_HOST, 9125);
  }

  @Test
  void csiUrlWithEnvJmxFetchHostKeepsJvmPropertyPrecedence() {
    // a JMXFetch override disables the URL, and the JVM property still outranks the env variable
    env("DD_DOGSTATSD_URL", CSI_DOGSTATSD_URL);
    env("DD_JMXFETCH_STATSD_HOST", "10.0.0.6");
    injectSysConfig("dd.dogstatsd.host", "10.0.0.5", false);

    assertStatsd("10.0.0.5", null);
  }

  @Test
  void dogStatsDUrlValueIsHiddenInTelemetry() {
    ConfigCollector.get().collect();
    env("DD_DOGSTATSD_URL", CSI_DOGSTATSD_URL);

    ConfigSetting url =
        ConfigCollector.get()
            .collect()
            .get(ConfigOrigin.ENV)
            .get(toCanonicalEnvVar("dogstatsd.url"));
    assertEquals("<hidden>", url.stringValue());
  }

  @TableTest({
    "scenario | url                                    | expectedHost                        ",
    "socket   | unix:///tmp/private-dogstatsd%20socket | unix:///tmp/private-dogstatsd socket",
    "UDP      | udp://private-dogstatsd.example:9125   | private-dogstatsd.example           ",
    "HTTP     | http://private-dogstatsd.example:9125  | private-dogstatsd.example           "
  })
  void dogStatsDUrlEndpointIsHiddenInDiagnostics(String url, String expectedHost) {
    Logger logger = (Logger) LoggerFactory.getLogger(Config.class);
    Level previousLevel = logger.getLevel();
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    logger.addAppender(appender);
    logger.setLevel(Level.DEBUG);
    try {
      env("DD_DOGSTATSD_URL", url);

      Config config = Config.get();
      assertEquals(expectedHost, config.getJmxFetchStatsdHost());
      assertTrue(config.toString().contains("jmxFetchStatsdHost='<hidden>'"));
      assertFalse(config.toString().contains("private-dogstatsd"));
      assertTrue(
          appender.list.stream()
              .anyMatch(event -> event.getFormattedMessage().startsWith("New instance:")));
      assertTrue(
          appender.list.stream()
              .noneMatch(event -> event.getFormattedMessage().contains("private-dogstatsd")));
    } finally {
      logger.setLevel(previousLevel);
      logger.detachAppender(appender);
      appender.stop();
    }
  }

  @Test
  void hostWithoutDogStatsDUrlIgnoresTheUrl() {
    env("DD_DOGSTATSD_URL", CSI_DOGSTATSD_URL);
    assertNull(Config.get().getStatsdHostWithoutDogStatsDUrl());

    env("DD_DOGSTATSD_HOST", "10.0.0.9");
    assertEquals("10.0.0.9", Config.get().getStatsdHostWithoutDogStatsDUrl());
    assertStatsd(CSI_DOGSTATSD_URL, null);
  }

  @Test
  void udpUrlWithoutPortIsNotOverriddenByDogStatsDPort() {
    env("DD_DOGSTATSD_URL", "udp://10.0.0.5");
    env("DD_DOGSTATSD_PORT", "9125");

    assertStatsd("10.0.0.5", 8125);
  }

  @Test
  void socketUrlDoesNotForcePortZeroOnHealthMetricsHostOverride() {
    // MeterInstaller combines the health host override with the StatsD port, so a socket URL
    // must not hand port 0 to a UDP health metrics host
    env("DD_DOGSTATSD_URL", CSI_DOGSTATSD_URL);
    env("DD_TRACE_HEALTH_METRICS_STATSD_HOST", "10.0.0.8");

    assertEquals("10.0.0.8", Config.get().getHealthMetricsStatsdHost());
    assertNull(Config.get().getHealthMetricsStatsdPort());
    assertStatsd(CSI_DOGSTATSD_URL, null);
  }

  @Test
  void httpUrlWithoutPortUsesDefaultPort() {
    env("DD_DOGSTATSD_URL", "http://10.0.0.5");
    env("DD_DOGSTATSD_PORT", "9125");

    assertStatsd("10.0.0.5", 8125);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "unix://",
        "unix:///",
        "unix://relative/path",
        "unix://localhost",
        "unix:///tmp/dsd.socket?x=1",
        "unix:///tmp/dsd.socket#x",
        "udp://",
        "http://",
        "https://localhost:8125",
        "not a url",
        "udp://127.0.0.1:65536",
        "http://127.0.0.1:65536",
        "udp://127.0.0.1:0",
        "udp://127.0.0.1:8125/not-a-statsd-endpoint",
        "http://127.0.0.1:8125?transport=tcp#x",
        "udp://127.0.0.1:8125#x",
        "udp://user@127.0.0.1:8125"
      })
  void unsupportedUrlFallsBackToDogStatsDHostAndPort(String url) {
    env("DD_DOGSTATSD_URL", url);
    env("DD_DOGSTATSD_PORT", "9125");

    assertStatsd(DEFAULT_AGENT_HOST, 9125);
  }

  @Test
  void systemPropertiesFollowTheSamePrecedence() {
    injectSysConfig("dd.dogstatsd.url", CSI_DOGSTATSD_URL, false);
    injectSysConfig("dd.dogstatsd.port", "8125", false);

    assertStatsd(CSI_DOGSTATSD_URL, null);
  }
}
