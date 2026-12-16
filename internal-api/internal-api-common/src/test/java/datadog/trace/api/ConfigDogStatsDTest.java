package datadog.trace.api;

import static datadog.trace.api.config.GeneralConfig.DOGSTATSD_ARGS;
import static datadog.trace.api.config.GeneralConfig.DOGSTATSD_NAMED_PIPE;
import static datadog.trace.api.config.GeneralConfig.DOGSTATSD_PATH;
import static datadog.trace.api.config.GeneralConfig.DOGSTATSD_PORT;
import static datadog.trace.api.config.GeneralConfig.STATSD_CLIENT_QUEUE_SIZE;
import static datadog.trace.api.config.GeneralConfig.STATSD_CLIENT_SOCKET_BUFFER;
import static datadog.trace.api.config.GeneralConfig.STATSD_CLIENT_SOCKET_TIMEOUT;
import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** Tests that {@link Config} delegates to the DogStatsD config group. */
@ExtendWith(WithConfigExtension.class)
class ConfigDogStatsDTest {
  @Test
  @SuppressWarnings("deprecation")
  @WithConfig(key = DOGSTATSD_PORT, value = "9125")
  @WithConfig(key = DOGSTATSD_NAMED_PIPE, value = "dsd-pipe")
  @WithConfig(key = DOGSTATSD_PATH, value = "/opt/dogstatsd")
  @WithConfig(key = DOGSTATSD_ARGS, value = "-a -b")
  @WithConfig(key = STATSD_CLIENT_QUEUE_SIZE, value = "512")
  @WithConfig(key = STATSD_CLIENT_SOCKET_BUFFER, value = "4096")
  @WithConfig(key = STATSD_CLIENT_SOCKET_TIMEOUT, value = "250")
  void readsSettingsFromTheGroup() {
    Config config = Config.get();

    assertEquals(9125, config.getDogsStatsDPort());
    assertEquals("dsd-pipe", config.getDogStatsDNamedPipe());
    assertEquals("/opt/dogstatsd", config.getDogStatsDPath());
    assertEquals(asList("-a", "-b"), config.getDogStatsDArgs());
    assertEquals(512, config.getStatsDClientQueueSize());
    assertEquals(4096, config.getStatsDClientSocketBuffer());
    assertEquals(250, config.getStatsDClientSocketTimeout());
  }

  @Test
  @WithConfig(key = DOGSTATSD_PORT, value = "9125")
  void keepsTheStatsdEndpointResolution() {
    Config config = Config.get();

    assertEquals(9125, config.getDogStatsDConfig().port());
    assertEquals(9125, config.getJmxFetchStatsdPort());
  }

  @Test
  void exposesTheSettingsWithPropertyOverrides() {
    Properties properties = new Properties();
    properties.setProperty(DOGSTATSD_PORT, "9125");
    properties.setProperty(DOGSTATSD_NAMED_PIPE, "dsd-pipe");

    Config config = Config.get(properties);

    assertEquals(9125, config.getDogStatsDConfig().port());
    assertEquals("dsd-pipe", config.getDogStatsDConfig().namedPipe());
    assertEquals(8125, Config.get().getDogStatsDConfig().port());
    assertNull(Config.get().getDogStatsDConfig().namedPipe());
  }
}
