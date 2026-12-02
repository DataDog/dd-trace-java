package datadog.config.internal;

import static datadog.config.internal.ConfigInternals.describe;
import static datadog.config.internal.ConfigInternals.runtimeKeyAtBuildTime;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import datadog.config.Config;
import javax.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class ConfigInternalsTest {
  @Test
  void isInstalledOnceByConfig() {
    ConfigInternals.isBuildTime(Config.builder().build());

    IllegalStateException exception =
        assertThrows(IllegalStateException.class, () -> ConfigInternals.install(null));
    assertEquals("Config internals are already installed", exception.getMessage());
  }

  @Test
  void describesKeysAndMasksSensitiveValues() {
    KeySpec<String> site = KeySpec.builder("DD_SITE", Conversion.STRING).build();
    KeySpec<String> apiKey =
        KeySpec.builder("DD_API_KEY", Conversion.STRING).sensitive(true).build();
    KeySpec<String> appKey =
        KeySpec.builder("DD_APP_KEY", Conversion.STRING).sensitive(true).build();

    assertEquals("IntakeConfig{}", describe("IntakeConfig"));
    assertEquals(
        "IntakeConfig{DD_SITE=datad0g.com, DD_API_KEY=****, DD_APP_KEY=null}",
        describe("IntakeConfig", site, "datad0g.com", apiKey, "secret", appKey, null));
  }

  @TableTest({
    "scenario     | binding                    | message                                                                                                                                                        ",
    "with binding | IastConfig.maxRangeCount() | IastConfig.maxRangeCount() reads DD_IAST_MAX_RANGE_COUNT, a runtime setting, from build-time code. Either declare it BUILD_TIME, or read it at runtime instead.",
    "no binding   |                            | DD_IAST_MAX_RANGE_COUNT is a runtime setting, read from build-time code. Either declare it BUILD_TIME, or read it at runtime instead.                          "
  })
  void namesBindingAndKeyOfRuntimeKeysReadAtBuildTime(@Nullable String binding, String message) {
    KeySpec<Integer> spec =
        KeySpec.builder("DD_IAST_MAX_RANGE_COUNT", Conversion.INTEGER).binding(binding).build();

    assertEquals(message, runtimeKeyAtBuildTime(spec).getMessage());
  }
}
