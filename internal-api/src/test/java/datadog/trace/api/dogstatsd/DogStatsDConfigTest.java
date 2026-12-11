package datadog.trace.api.dogstatsd;

import static datadog.config.test.ConfigAssertions.assertRuntimeKeyAtBuildTime;
import static datadog.trace.api.dogstatsd.DogStatsDConfig.DOG_STATS_D_CONFIG_DESC;
import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import datadog.config.test.TestConfigs;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class DogStatsDConfigTest {
  @Test
  void readsTheDeclaredDefaults() {
    DogStatsDConfig config = TestConfigs.create(DOG_STATS_D_CONFIG_DESC);

    assertEquals(8125, config.port());
    assertNull(config.namedPipe());
    assertNull(config.path());
    assertEquals(emptyList(), config.args());
    assertNull(config.clientQueueSize());
    assertNull(config.clientSocketBuffer());
    assertNull(config.clientSocketTimeout());
  }

  @Test
  void readsConfiguredValues() {
    DogStatsDConfig config =
        TestConfigs.builder()
            .set("DD_DOGSTATSD_PORT", "9125")
            .set("DD_DOGSTATSD_PIPE_NAME", "dsd-pipe")
            .set("DD_DOGSTATSD_PATH", "/opt/dogstatsd")
            .set("DD_DOGSTATSD_ARGS", "--config /etc/dsd.yaml")
            .set("DD_STATSD_CLIENT_QUEUE_SIZE", "512")
            .set("DD_STATSD_CLIENT_SOCKET_BUFFER", "4096")
            .set("DD_STATSD_CLIENT_SOCKET_TIMEOUT", "250")
            .build()
            .load(DOG_STATS_D_CONFIG_DESC);

    assertEquals(9125, config.port());
    assertEquals("dsd-pipe", config.namedPipe());
    assertEquals("/opt/dogstatsd", config.path());
    assertEquals(asList("--config", "/etc/dsd.yaml"), config.args());
    assertEquals(512, config.clientQueueSize());
    assertEquals(4096, config.clientSocketBuffer());
    assertEquals(250, config.clientSocketTimeout());
  }

  @Test
  void skipsAnInvalidPort() {
    DogStatsDConfig config = TestConfigs.create(DOG_STATS_D_CONFIG_DESC, "DD_DOGSTATSD_PORT", "x");

    assertEquals(8125, config.port());
  }

  @TableTest({
    "scenario              | value      | expected",
    "blank                 | ' '        | []      ",
    "space separated       | '-a -b'    | [-a, -b]",
    "comma separated       | '-a,-b'    | [-a, -b]",
    "mixed separators      | ' -a, -b ' | [-a, -b]",
    "duplicates dropped    | '-a -b -a' | [-a, -b]",
    "one character dropped | 'a bb c'   | [bb]    ",
    "empty items dropped   | '-a,,-b'   | [-a, -b]"
  })
  void splitsTheArguments(String value, List<String> expected) {
    DogStatsDConfig config =
        TestConfigs.create(DOG_STATS_D_CONFIG_DESC, "DD_DOGSTATSD_ARGS", value);

    assertEquals(expected, config.args());
  }

  @Test
  void holdsOnlyRuntimeSettings() {
    DogStatsDConfig config =
        TestConfigs.builder().buildTime().build().load(DOG_STATS_D_CONFIG_DESC);

    assertRuntimeKeyAtBuildTime("DogStatsDConfig.port()", "DD_DOGSTATSD_PORT", config::port);
    assertRuntimeKeyAtBuildTime(
        "DogStatsDConfig.namedPipe()", "DD_DOGSTATSD_PIPE_NAME", config::namedPipe);
    assertRuntimeKeyAtBuildTime(
        "DogStatsDConfig.configuredArgs()", "DD_DOGSTATSD_ARGS", config::args);
  }
}
