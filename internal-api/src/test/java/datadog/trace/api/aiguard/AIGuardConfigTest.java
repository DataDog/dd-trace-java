package datadog.trace.api.aiguard;

import static datadog.config.test.ConfigAssertions.assertRuntimeKeyAtBuildTime;
import static datadog.trace.api.aiguard.AIGuardConfig.AI_GUARD_CONFIG_DESC;
import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.Config;
import datadog.config.test.RecordingConfigReporter;
import datadog.config.test.TestConfigs;
import javax.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class AIGuardConfigTest {
  @Test
  void readsDeclaredDefaults() {
    AIGuardConfig config = TestConfigs.create(AI_GUARD_CONFIG_DESC);

    assertFalse(config.enabled());
    assertNull(config.configuredEndpoint());
    assertEquals(10_000, config.timeout());
    assertEquals(512 * 1024, config.maxContentSize());
    assertEquals(16, config.maxMessagesLength());
    assertTrue(config.redactionEnabled());
    assertEquals("datadoghq.com", config.site());
    assertEquals("https://app.datadoghq.com/api/v2/ai-guard", config.endpoint());
  }

  @Test
  void readsConfiguredValues() {
    AIGuardConfig config =
        TestConfigs.builder()
            .set("DD_AI_GUARD_ENABLED", "true")
            .set("DD_AI_GUARD_ENDPOINT", "https://ai-guard.example")
            .set("DD_AI_GUARD_TIMEOUT", "5")
            .set("DD_AI_GUARD_MAX_CONTENT_SIZE", "10")
            .set("DD_AI_GUARD_MAX_MESSAGES_LENGTH", "3")
            .set("DD_AI_GUARD_REDACTION_ENABLED", "false")
            .set("DD_SITE", "datad0g.com")
            .build()
            .load(AI_GUARD_CONFIG_DESC);

    assertTrue(config.enabled());
    assertEquals(5, config.timeout());
    assertEquals(10, config.maxContentSize());
    assertEquals(3, config.maxMessagesLength());
    assertFalse(config.redactionEnabled());
    assertEquals("https://ai-guard.example", config.endpoint());
    assertEquals(
        "AIGuardConfig{DD_AI_GUARD_ENABLED=true, DD_AI_GUARD_ENDPOINT=https://ai-guard.example, "
            + "DD_AI_GUARD_TIMEOUT=5, DD_AI_GUARD_MAX_CONTENT_SIZE=10, "
            + "DD_AI_GUARD_MAX_MESSAGES_LENGTH=3, DD_AI_GUARD_REDACTION_ENABLED=false, "
            + "DD_SITE=datad0g.com}",
        config.toString());
  }

  @TableTest({
    "scenario        | endpoint                 | site        | expected                                 ",
    "configured      | https://ai-guard.example |             | https://ai-guard.example                 ",
    "configured site | https://ai-guard.example | datad0g.com | https://ai-guard.example                 ",
    "blank           | '  '                     |             | https://app.datadoghq.com/api/v2/ai-guard",
    "unset           |                          |             | https://app.datadoghq.com/api/v2/ai-guard",
    "site            |                          | datad0g.com | https://app.datad0g.com/api/v2/ai-guard  "
  })
  void derivesEndpoint(@Nullable String endpoint, @Nullable String site, String expected) {
    AIGuardConfig config =
        TestConfigs.create(AI_GUARD_CONFIG_DESC, "DD_AI_GUARD_ENDPOINT", endpoint, "DD_SITE", site);

    assertEquals(expected, config.endpoint());
  }

  /** An invalid value reads as the declared default: a typo leaves redaction on. */
  @TableTest({
    "scenario    | value         | expected",
    "default     |               | true    ",
    "kill switch | false         | false   ",
    "numeric     | 0             | false   ",
    "upper case  | FALSE         | false   ",
    "mixed case  | True          | true    ",
    "invalid     | not-a-boolean | true    "
  })
  void readsRedactionKillSwitch(@Nullable String value, boolean expected) {
    AIGuardConfig config =
        TestConfigs.create(AI_GUARD_CONFIG_DESC, "DD_AI_GUARD_REDACTION_ENABLED", value);

    assertEquals(expected, config.redactionEnabled());
  }

  @Test
  void resolvesAndReportsEachKeyOnce() {
    RecordingConfigReporter reporter = new RecordingConfigReporter();
    Config config =
        TestConfigs.builder().set("DD_AI_GUARD_ENABLED", "true").reporter(reporter).build();

    AIGuardConfigDescriptor.INSTANCE.create(config);
    AIGuardConfigDescriptor.INSTANCE.create(config);

    assertEquals(
        asList(
            "DD_AI_GUARD_ENABLED 1 DEFAULT false",
            "DD_AI_GUARD_ENABLED 2 CODE true",
            "DD_AI_GUARD_ENABLED 3 CODE true",
            "DD_AI_GUARD_ENDPOINT 1 DEFAULT null",
            "DD_AI_GUARD_TIMEOUT 1 DEFAULT 10000",
            "DD_AI_GUARD_MAX_CONTENT_SIZE 1 DEFAULT 524288",
            "DD_AI_GUARD_MAX_MESSAGES_LENGTH 1 DEFAULT 16",
            "DD_AI_GUARD_REDACTION_ENABLED 1 DEFAULT true",
            "DD_SITE 1 DEFAULT datadoghq.com"),
        reporter.reports());
  }

  @Test
  void holdsOnlyRuntimeSettings() {
    AIGuardConfig config =
        TestConfigs.builder()
            .set("DD_AI_GUARD_ENABLED", "true")
            .buildTime()
            .build()
            .load(AI_GUARD_CONFIG_DESC);

    assertEquals("AIGuardConfig{}", config.toString());
    assertRuntimeKeyAtBuildTime("AIGuardConfig.enabled()", "DD_AI_GUARD_ENABLED", config::enabled);
    assertRuntimeKeyAtBuildTime(
        "AIGuardConfig.configuredEndpoint()", "DD_AI_GUARD_ENDPOINT", config::configuredEndpoint);
    assertRuntimeKeyAtBuildTime("AIGuardConfig.timeout()", "DD_AI_GUARD_TIMEOUT", config::timeout);
    assertRuntimeKeyAtBuildTime(
        "AIGuardConfig.maxContentSize()", "DD_AI_GUARD_MAX_CONTENT_SIZE", config::maxContentSize);
    assertRuntimeKeyAtBuildTime(
        "AIGuardConfig.maxMessagesLength()",
        "DD_AI_GUARD_MAX_MESSAGES_LENGTH",
        config::maxMessagesLength);
    assertRuntimeKeyAtBuildTime(
        "AIGuardConfig.redactionEnabled()",
        "DD_AI_GUARD_REDACTION_ENABLED",
        config::redactionEnabled);
    assertRuntimeKeyAtBuildTime("AIGuardConfig.site()", "DD_SITE", config::site);
    assertRuntimeKeyAtBuildTime(
        "AIGuardConfig.configuredEndpoint()", "DD_AI_GUARD_ENDPOINT", config::endpoint);
  }
}
