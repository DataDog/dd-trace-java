package datadog.trace.api.appsec;

import static datadog.config.test.ConfigAssertions.assertRuntimeKeyAtBuildTime;
import static datadog.trace.api.ProductActivation.ENABLED_INACTIVE;
import static datadog.trace.api.ProductActivation.FULLY_DISABLED;
import static datadog.trace.api.ProductActivation.FULLY_ENABLED;
import static datadog.trace.api.UserIdCollectionMode.ANONYMIZATION;
import static datadog.trace.api.UserIdCollectionMode.IDENTIFICATION;
import static datadog.trace.api.appsec.AppSecConfig.APP_SEC_CONFIG_DESC;
import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.test.RecordingConfigReporter;
import datadog.config.test.TestConfigs;
import datadog.trace.api.ProductActivation;
import datadog.trace.api.UserIdCollectionMode;
import javax.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class AppSecConfigTest {
  @Test
  void readsTheDeclaredDefaults() {
    AppSecConfig config = TestConfigs.create(APP_SEC_CONFIG_DESC);

    assertEquals(ENABLED_INACTIVE, config.activation());
    assertTrue(config.raspEnabled());
    assertNull(config.rulesFile());
    assertEquals(100, config.traceRateLimit());
    assertTrue(config.wafMetrics());
    assertEquals(100000, config.wafTimeout());
    assertEquals("", config.agenticOnboarding());
    assertNull(config.obfuscationParameterKeyRegexp());
    assertNull(config.obfuscationParameterValueRegexp());
    assertNull(config.httpBlockedTemplateHtml());
    assertNull(config.httpBlockedTemplateJson());
    assertNull(config.ipHeader());
    assertEquals(IDENTIFICATION, config.userIdCollectionMode());
    assertEquals(10000000, config.bodyParsingSizeLimit());
    assertEquals(4096, config.maxFileContentBytes());
    assertEquals(25, config.maxFileContentCount());
    assertTrue(config.stackTraceEnabled());
    assertEquals(2, config.maxStackTraces());
    assertEquals(32, config.maxStackTraceDepth());
  }

  @Test
  void reportsTheDeclaredDefaults() {
    RecordingConfigReporter reporter = new RecordingConfigReporter();

    TestConfigs.builder().reporter(reporter).build().load(APP_SEC_CONFIG_DESC);

    assertEquals(
        asList(
            "DD_APPSEC_ENABLED 1 DEFAULT inactive",
            "DD_APPSEC_RASP_ENABLED 1 DEFAULT true",
            "DD_APPSEC_RULES 1 DEFAULT ",
            "DD_APPSEC_TRACE_RATE_LIMIT 1 DEFAULT 100",
            "DD_APPSEC_WAF_METRICS 1 DEFAULT true",
            "DD_APPSEC_WAF_TIMEOUT 1 DEFAULT 100000",
            "DD_APPSEC_AGENTIC_ONBOARDING 1 DEFAULT ",
            "DD_APPSEC_OBFUSCATION_PARAMETER_KEY_REGEXP 1 DEFAULT null",
            "DD_APPSEC_OBFUSCATION_PARAMETER_VALUE_REGEXP 1 DEFAULT null",
            "DD_APPSEC_HTTP_BLOCKED_TEMPLATE_HTML 1 DEFAULT ",
            "DD_APPSEC_HTTP_BLOCKED_TEMPLATE_JSON 1 DEFAULT ",
            "DD_APPSEC_IPHEADER 1 DEFAULT null",
            "DD_APPSEC_AUTO_USER_INSTRUMENTATION_MODE 1 DEFAULT null",
            "DD_APPSEC_AUTOMATED_USER_EVENTS_TRACKING 1 DEFAULT null",
            "DD_APPSEC_BODY_PARSING_SIZE_LIMIT 1 DEFAULT 10000000",
            "DD_APPSEC_MAX_FILE_CONTENT_BYTES 1 DEFAULT 4096",
            "DD_APPSEC_MAX_FILE_CONTENT_COUNT 1 DEFAULT 25",
            "DD_APPSEC_STACK_TRACE_ENABLED 1 DEFAULT true",
            "DD_APPSEC_MAX_STACK_TRACES 1 DEFAULT 2",
            "DD_APPSEC_MAX_STACK_TRACE_DEPTH 1 DEFAULT 32"),
        reporter.reports());
  }

  @Test
  void readsConfiguredValues() {
    AppSecConfig config =
        TestConfigs.builder()
            .set("DD_APPSEC_ENABLED", "true")
            .set("DD_APPSEC_RASP_ENABLED", "false")
            .set("DD_APPSEC_RULES", "/rules.json")
            .set("DD_APPSEC_TRACE_RATE_LIMIT", "10")
            .set("DD_APPSEC_WAF_METRICS", "false")
            .set("DD_APPSEC_WAF_TIMEOUT", "500")
            .set("DD_APPSEC_AGENTIC_ONBOARDING", "cursor")
            .set("DD_APPSEC_OBFUSCATION_PARAMETER_KEY_REGEXP", "key")
            .set("DD_APPSEC_OBFUSCATION_PARAMETER_VALUE_REGEXP", "value")
            .set("DD_APPSEC_HTTP_BLOCKED_TEMPLATE_HTML", "/blocked.html")
            .set("DD_APPSEC_HTTP_BLOCKED_TEMPLATE_JSON", "/blocked.json")
            .set("DD_APPSEC_IPHEADER", "X-Client-Ip")
            .set("DD_APPSEC_AUTO_USER_INSTRUMENTATION_MODE", "anon")
            .set("DD_APPSEC_BODY_PARSING_SIZE_LIMIT", "1000")
            .set("DD_APPSEC_MAX_FILE_CONTENT_BYTES", "64")
            .set("DD_APPSEC_MAX_FILE_CONTENT_COUNT", "3")
            .set("DD_APPSEC_STACK_TRACE_ENABLED", "false")
            .set("DD_APPSEC_MAX_STACK_TRACES", "5")
            .set("DD_APPSEC_MAX_STACK_TRACE_DEPTH", "16")
            .build()
            .load(APP_SEC_CONFIG_DESC);

    assertEquals(FULLY_ENABLED, config.activation());
    assertFalse(config.raspEnabled());
    assertEquals("/rules.json", config.rulesFile());
    assertEquals(10, config.traceRateLimit());
    assertFalse(config.wafMetrics());
    assertEquals(500, config.wafTimeout());
    assertEquals("cursor", config.agenticOnboarding());
    assertEquals("key", config.obfuscationParameterKeyRegexp());
    assertEquals("value", config.obfuscationParameterValueRegexp());
    assertEquals("/blocked.html", config.httpBlockedTemplateHtml());
    assertEquals("/blocked.json", config.httpBlockedTemplateJson());
    assertEquals("X-Client-Ip", config.ipHeader());
    assertEquals(ANONYMIZATION, config.userIdCollectionMode());
    assertEquals(1000, config.bodyParsingSizeLimit());
    assertEquals(64, config.maxFileContentBytes());
    assertEquals(3, config.maxFileContentCount());
    assertFalse(config.stackTraceEnabled());
    assertEquals(5, config.maxStackTraces());
    assertEquals(16, config.maxStackTraceDepth());
  }

  @TableTest({
    "scenario       | enabled  | expected        ",
    "unset          |          | ENABLED_INACTIVE",
    "blank is unset | ' '      | ENABLED_INACTIVE",
    "inactive       | inactive | ENABLED_INACTIVE",
    "true           | TRUE     | FULLY_ENABLED   ",
    "one            | 1        | FULLY_ENABLED   ",
    "false          | false    | FULLY_DISABLED  ",
    "anything else  | auto     | FULLY_DISABLED  "
  })
  void readsTheActivation(@Nullable String enabled, ProductActivation expected) {
    AppSecConfig config = TestConfigs.create(APP_SEC_CONFIG_DESC, "DD_APPSEC_ENABLED", enabled);

    assertEquals(expected, config.activation());
  }

  @TableTest({
    "scenario       | mode           | tracking | expected      ",
    "unset          |                |          | IDENTIFICATION",
    "mode           | anonymization  |          | ANONYMIZATION ",
    "unknown mode   | none           |          | DISABLED      ",
    "tracking       |                | safe     | ANONYMIZATION ",
    "mode wins      | identification | disabled | IDENTIFICATION",
    "blank is unset | ' '            | extended | IDENTIFICATION"
  })
  void readsTheUserIdCollectionMode(
      @Nullable String mode, @Nullable String tracking, UserIdCollectionMode expected) {
    AppSecConfig config =
        TestConfigs.builder()
            .set("DD_APPSEC_AUTO_USER_INSTRUMENTATION_MODE", mode)
            .set("DD_APPSEC_AUTOMATED_USER_EVENTS_TRACKING", tracking)
            .build()
            .load(APP_SEC_CONFIG_DESC);

    assertEquals(expected, config.userIdCollectionMode());
  }

  @Test
  void readsTheEmptyFilesAsUnset() {
    AppSecConfig config =
        TestConfigs.builder()
            .set("DD_APPSEC_RULES", "")
            .set("DD_APPSEC_HTTP_BLOCKED_TEMPLATE_HTML", "")
            .set("DD_APPSEC_HTTP_BLOCKED_TEMPLATE_JSON", "")
            .build()
            .load(APP_SEC_CONFIG_DESC);

    assertNull(config.rulesFile());
    assertNull(config.httpBlockedTemplateHtml());
    assertNull(config.httpBlockedTemplateJson());
  }

  @Test
  void readsTheDeprecatedStackTraceKeys() {
    AppSecConfig config =
        TestConfigs.builder()
            .set("DD_APPSEC_STACKTRACE_ENABLED", "false")
            .set("DD_APPSEC_MAX_STACKTRACES", "7")
            .set("DD_APPSEC_MAX_STACKTRACE_DEPTH", "8")
            .build()
            .load(APP_SEC_CONFIG_DESC);

    assertFalse(config.stackTraceEnabled());
    assertEquals(7, config.maxStackTraces());
    assertEquals(8, config.maxStackTraceDepth());
  }

  @Test
  void readsTheActivationAndRaspFromABuildTimeConfig() {
    AppSecConfig config =
        TestConfigs.builder()
            .set("DD_APPSEC_ENABLED", "false")
            .set("DD_APPSEC_RASP_ENABLED", "false")
            .set("DD_APPSEC_MAX_FILE_CONTENT_BYTES", "64")
            .set("DD_APPSEC_MAX_FILE_CONTENT_COUNT", "3")
            .buildTime()
            .build()
            .load(APP_SEC_CONFIG_DESC);

    assertEquals(FULLY_DISABLED, config.activation());
    assertFalse(config.raspEnabled());
    assertEquals(64, config.maxFileContentBytes());
    assertEquals(3, config.maxFileContentCount());
    assertRuntimeKeyAtBuildTime(
        "AppSecConfig.wafTimeout()", "DD_APPSEC_WAF_TIMEOUT", config::wafTimeout);
    assertRuntimeKeyAtBuildTime(
        "AppSecConfig.configuredRulesFile()", "DD_APPSEC_RULES", config::rulesFile);
  }
}
