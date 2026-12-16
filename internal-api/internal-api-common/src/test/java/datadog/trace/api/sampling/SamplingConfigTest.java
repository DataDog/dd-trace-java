package datadog.trace.api.sampling;

import static datadog.config.test.ConfigAssertions.assertRuntimeKeyAtBuildTime;
import static datadog.trace.api.sampling.SamplingConfig.SAMPLING_CONFIG_DESC;
import static java.util.Collections.emptyMap;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.test.TestConfigs;
import java.util.HashMap;
import java.util.Map;
import javax.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class SamplingConfigTest {
  @Test
  void readsDeclaredDefaults() {
    SamplingConfig config = TestConfigs.create(SAMPLING_CONFIG_DESC);

    assertTrue(config.prioritySamplingEnabled());
    assertNull(config.prioritySamplingForce());
    assertEquals(emptyMap(), config.serviceRules());
    assertEquals(emptyMap(), config.operationRules());
    assertNull(config.traceSamplingRules());
    assertNull(config.traceSampleRate());
    assertEquals(100, config.traceRateLimit());
    assertNull(config.spanSamplingRules());
    assertNull(config.spanSamplingRulesFile());
    assertFalse(config.mechanismValidationDisabled());
  }

  @Test
  void readsConfiguredValues() {
    SamplingConfig config =
        TestConfigs.builder()
            .set("DD_PRIORITY_SAMPLING", "false")
            .set("DD_PRIORITY_SAMPLING_FORCE", "keep")
            .set("DD_TRACE_SAMPLING_SERVICE_RULES", "service1:0.5,service2:1")
            .set("DD_TRACE_SAMPLING_OPERATION_RULES", "operation:0.2")
            .set("DD_TRACE_SAMPLING_RULES", "[{\"sample_rate\":0.3}]")
            .set("DD_TRACE_SAMPLE_RATE", "0.25")
            .set("DD_TRACE_RATE_LIMIT", "50")
            .set("DD_SPAN_SAMPLING_RULES", "[{\"service\":\"service1\"}]")
            .set("DD_SPAN_SAMPLING_RULES_FILE", "/path/to/rules.json")
            .set("DD_TRACE_SAMPLING_MECHANISM_VALIDATION_DISABLED", "true")
            .build()
            .load(SAMPLING_CONFIG_DESC);

    assertFalse(config.prioritySamplingEnabled());
    assertEquals("keep", config.prioritySamplingForce());
    Map<String, String> serviceRules = new HashMap<>();
    serviceRules.put("service1", "0.5");
    serviceRules.put("service2", "1");
    assertEquals(serviceRules, config.serviceRules());
    assertEquals(singletonMap("operation", "0.2"), config.operationRules());
    assertEquals("[{\"sample_rate\":0.3}]", config.traceSamplingRules());
    assertEquals(0.25, config.traceSampleRate());
    assertEquals(50, config.traceRateLimit());
    assertEquals("[{\"service\":\"service1\"}]", config.spanSamplingRules());
    assertEquals("/path/to/rules.json", config.spanSamplingRulesFile());
    assertTrue(config.mechanismValidationDisabled());
  }

  @TableTest({
    "scenario | value   | expected",
    "unset    |         |         ",
    "rate     | 0.5     | 0.5     ",
    "integer  | 1       | 1.0     ",
    "blank    | '  '    |         ",
    "invalid  | invalid |         "
  })
  void readsTheSampleRate(@Nullable String value, @Nullable Double expected) {
    SamplingConfig config = TestConfigs.create(SAMPLING_CONFIG_DESC, "DD_TRACE_SAMPLE_RATE", value);

    assertEquals(expected, config.traceSampleRate());
  }

  @TableTest({
    "scenario | value | expected",
    "unset    |       | 100     ",
    "set      | 25    | 25      ",
    "invalid  | many  | 100     ",
    "decimal  | 2.5   | 100     "
  })
  void readsTheRateLimit(@Nullable String value, int expected) {
    SamplingConfig config = TestConfigs.create(SAMPLING_CONFIG_DESC, "DD_TRACE_RATE_LIMIT", value);

    assertEquals(expected, config.traceRateLimit());
  }

  @TableTest({
    "scenario   | value         | expected",
    "default    |               | true    ",
    "disabled   | false         | false   ",
    "numeric    | 0             | false   ",
    "upper case | FALSE         | false   ",
    "invalid    | not-a-boolean | true    "
  })
  void readsThePrioritySamplingSwitch(@Nullable String value, boolean expected) {
    SamplingConfig config = TestConfigs.create(SAMPLING_CONFIG_DESC, "DD_PRIORITY_SAMPLING", value);

    assertEquals(expected, config.prioritySamplingEnabled());
  }

  @TableTest({
    "scenario    | value                   | expected",
    "unset       |                         | 0       ",
    "one entry   | service:0.5             | 1       ",
    "space list  | 'service:0.5 other:1'   | 2       ",
    "empty value | 'service:'              | 0       ",
    "invalid     | 'service:0.5,other one' | 0       "
  })
  void parsesTheServiceRules(@Nullable String value, int expected) {
    SamplingConfig config =
        TestConfigs.create(SAMPLING_CONFIG_DESC, "DD_TRACE_SAMPLING_SERVICE_RULES", value);

    assertEquals(expected, config.serviceRules().size());
  }

  @Test
  void exposesUnmodifiableRules() {
    SamplingConfig config =
        TestConfigs.create(SAMPLING_CONFIG_DESC, "DD_TRACE_SAMPLING_OPERATION_RULES", "op:0.1");

    assertThrows(
        UnsupportedOperationException.class, () -> config.operationRules().put("other", "1"));
  }

  @Test
  void holdsNoBuildTimeSetting() {
    SamplingConfig config = TestConfigs.builder().buildTime().build().load(SAMPLING_CONFIG_DESC);

    assertRuntimeKeyAtBuildTime(
        "SamplingConfig.traceSampleRate()", "DD_TRACE_SAMPLE_RATE", config::traceSampleRate);
    assertRuntimeKeyAtBuildTime(
        "SamplingConfig.prioritySamplingEnabled()",
        "DD_PRIORITY_SAMPLING",
        config::prioritySamplingEnabled);
  }
}
