package datadog.config;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.tabletest.junit.TableTest;

class ConfigOriginTest {
  @TableTest({
    "scenario            | origin              | value              ",
    "environment         | ENV                 | env_var            ",
    "remote config       | REMOTE              | remote_config      ",
    "system properties   | JVM_PROP            | jvm_prop           ",
    "local stable config | LOCAL_STABLE_CONFIG | local_stable_config",
    "fleet stable config | FLEET_STABLE_CONFIG | fleet_stable_config",
    "code                | CODE                | code               ",
    "dd config           | DD_CONFIG           | dd_config          ",
    "unknown             | UNKNOWN             | unknown            ",
    "calculated          | CALCULATED          | calculated         ",
    "default             | DEFAULT             | default            "
  })
  void sendsTelemetryValue(ConfigOrigin origin, String value) {
    assertEquals(value, origin.value);
  }
}
