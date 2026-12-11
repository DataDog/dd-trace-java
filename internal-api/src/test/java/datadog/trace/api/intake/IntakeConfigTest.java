package datadog.trace.api.intake;

import static datadog.config.test.ConfigAssertions.assertRuntimeKeyAtBuildTime;
import static datadog.trace.api.intake.IntakeConfig.INTAKE_CONFIG_DESC;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import datadog.config.test.TestConfigs;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.tabletest.junit.TableTest;

class IntakeConfigTest {
  @TempDir Path dir;

  @Test
  void readsDeclaredDefaults() {
    IntakeConfig config = TestConfigs.create(INTAKE_CONFIG_DESC);

    assertEquals("datadoghq.com", config.site());
    assertNull(config.apiKey());
    assertNull(config.applicationKey());
  }

  @Test
  void readsConfiguredValuesAndMasksKeys() {
    IntakeConfig config =
        TestConfigs.create(
            INTAKE_CONFIG_DESC,
            "DD_SITE",
            "datad0g.com",
            "DD_API_KEY",
            "secret-api-key",
            "DD_APPLICATION_KEY",
            "secret-app-key");

    assertEquals("datad0g.com", config.site());
    assertEquals("secret-api-key", config.apiKey());
    assertEquals("secret-app-key", config.applicationKey());
    String description = config.toString();
    assertEquals(
        "IntakeConfig{DD_SITE=datad0g.com, DD_API_KEY=****, DD_API_KEY_FILE=null, "
            + "DD_APPLICATION_KEY=****, DD_APPLICATION_KEY_FILE=null}",
        description);
    assertFalse(description.contains("secret"));
  }

  @TableTest({
    "scenario   | applicationKey | appKey | expected",
    "name       | name-key       |        | name-key",
    "alias      |                | alias  | alias   ",
    "name first | name-key       | alias  | name-key",
    "neither    |                |        |         "
  })
  void readsApplicationKeyAlias(
      @Nullable String applicationKey, @Nullable String appKey, @Nullable String expected) {
    IntakeConfig config =
        TestConfigs.create(
            INTAKE_CONFIG_DESC, "DD_APPLICATION_KEY", applicationKey, "DD_APP_KEY", appKey);

    assertEquals(expected, config.applicationKey());
  }

  @Test
  void readsTrimmedKeysFromFiles() throws IOException {
    Path apiKeyFile = write("api-key", " file-api-key \n");
    Path applicationKeyFile = write("app-key", "\tfile-app-key\n");

    IntakeConfig config =
        TestConfigs.create(
            INTAKE_CONFIG_DESC,
            "DD_API_KEY",
            "configured-api-key",
            "DD_API_KEY_FILE",
            apiKeyFile.toString(),
            "DD_APPLICATION_KEY",
            "configured-app-key",
            "DD_APPLICATION_KEY_FILE",
            applicationKeyFile.toString());

    assertEquals("file-api-key", config.apiKey());
    assertEquals("file-app-key", config.applicationKey());
  }

  @Test
  void readsConfiguredKeysWhenFilesAreMissing() {
    String missing = this.dir.resolve("missing").toString();

    IntakeConfig config =
        TestConfigs.create(
            INTAKE_CONFIG_DESC,
            "DD_API_KEY",
            "configured-api-key",
            "DD_API_KEY_FILE",
            missing,
            "DD_APP_KEY",
            "configured-app-key",
            "DD_APPLICATION_KEY_FILE",
            missing);

    assertEquals("configured-api-key", config.apiKey());
    assertEquals("configured-app-key", config.applicationKey());
  }

  @Test
  void holdsOnlyRuntimeSettings() {
    IntakeConfig config =
        TestConfigs.builder()
            .set("DD_API_KEY", "secret-api-key")
            .buildTime()
            .build()
            .load(INTAKE_CONFIG_DESC);

    assertEquals("IntakeConfig{}", config.toString());
    assertRuntimeKeyAtBuildTime("IntakeConfig.site()", "DD_SITE", config::site);
    assertRuntimeKeyAtBuildTime(
        "IntakeConfig.configuredApiKey()", "DD_API_KEY", config::configuredApiKey);
    assertRuntimeKeyAtBuildTime("IntakeConfig.apiKeyFile()", "DD_API_KEY_FILE", config::apiKey);
    assertRuntimeKeyAtBuildTime(
        "IntakeConfig.configuredApplicationKey()",
        "DD_APPLICATION_KEY",
        config::configuredApplicationKey);
    assertRuntimeKeyAtBuildTime(
        "IntakeConfig.applicationKeyFile()", "DD_APPLICATION_KEY_FILE", config::applicationKey);
  }

  private Path write(String name, String content) throws IOException {
    return Files.write(this.dir.resolve(name), content.getBytes(UTF_8));
  }
}
