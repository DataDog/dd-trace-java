package datadog.trace.api;

import static datadog.trace.api.config.OtlpConfig.TRACE_OTEL_ENABLED;
import static datadog.trace.api.config.TracerConfig.PRIORITY_SAMPLING;
import static datadog.trace.api.config.TracerConfig.PRIORITY_SAMPLING_FORCE;
import static datadog.trace.api.config.TracerConfig.SAMPLING_MECHANISM_VALIDATION_DISABLED;
import static datadog.trace.api.config.TracerConfig.SPAN_SAMPLING_RULES;
import static datadog.trace.api.config.TracerConfig.SPAN_SAMPLING_RULES_FILE;
import static datadog.trace.api.config.TracerConfig.TRACE_RATE_LIMIT;
import static datadog.trace.api.config.TracerConfig.TRACE_SAMPLE_RATE;
import static datadog.trace.api.config.TracerConfig.TRACE_SAMPLING_OPERATION_RULES;
import static datadog.trace.api.config.TracerConfig.TRACE_SAMPLING_RULES;
import static datadog.trace.api.config.TracerConfig.TRACE_SAMPLING_SERVICE_RULES;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** Tests that {@link Config} delegates to the sampling config group. */
@ExtendWith(WithConfigExtension.class)
class ConfigSamplingTest {
  @Test
  @SuppressWarnings("deprecation")
  @WithConfig(key = PRIORITY_SAMPLING, value = "false")
  @WithConfig(key = PRIORITY_SAMPLING_FORCE, value = "drop")
  @WithConfig(key = TRACE_SAMPLING_SERVICE_RULES, value = "service:0.5")
  @WithConfig(key = TRACE_SAMPLING_OPERATION_RULES, value = "operation:0.2")
  @WithConfig(key = TRACE_SAMPLING_RULES, value = "[{\"sample_rate\":0.3}]")
  @WithConfig(key = TRACE_SAMPLE_RATE, value = "0.25")
  @WithConfig(key = TRACE_RATE_LIMIT, value = "50")
  @WithConfig(key = SPAN_SAMPLING_RULES, value = "[{\"service\":\"service\"}]")
  @WithConfig(key = SPAN_SAMPLING_RULES_FILE, value = "/path/to/rules.json")
  @WithConfig(key = SAMPLING_MECHANISM_VALIDATION_DISABLED, value = "true")
  void readsSettingsFromTheGroup() {
    Config config = Config.get();

    assertFalse(config.isPrioritySamplingEnabled());
    assertEquals("drop", config.getPrioritySamplingForce());
    assertEquals(singletonMap("service", "0.5"), config.getTraceSamplingServiceRules());
    assertEquals(singletonMap("operation", "0.2"), config.getTraceSamplingOperationRules());
    assertEquals("[{\"sample_rate\":0.3}]", config.getTraceSamplingRules());
    assertEquals(0.25, config.getTraceSampleRate());
    assertEquals(50, config.getTraceRateLimit());
    assertEquals("[{\"service\":\"service\"}]", config.getSpanSamplingRules());
    assertEquals("/path/to/rules.json", config.getSpanSamplingRulesFile());
    assertTrue(config.isSamplingMechanismValidationDisabled());
  }

  @Test
  @SuppressWarnings("deprecation")
  void readsTheDefaults() {
    Config config = Config.get();

    assertTrue(config.isPrioritySamplingEnabled());
    assertNull(config.getPrioritySamplingForce());
    assertTrue(config.getTraceSamplingServiceRules().isEmpty());
    assertTrue(config.getTraceSamplingOperationRules().isEmpty());
    assertNull(config.getTraceSamplingRules());
    assertNull(config.getTraceSampleRate());
    assertEquals(100, config.getTraceRateLimit());
    assertNull(config.getSpanSamplingRules());
    assertNull(config.getSpanSamplingRulesFile());
    assertFalse(config.isSamplingMechanismValidationDisabled());
  }

  @Test
  @WithConfig(key = "TRACE_SAMPLING_SERVICE_RULES", value = "a:1,b:0.5", env = true)
  @WithConfig(key = TRACE_SAMPLING_SERVICE_RULES, value = "b:0.1,c:0")
  void mergesTheRulesOfEverySource() {
    Map<String, String> expected = new HashMap<>();
    expected.put("a", "1");
    expected.put("b", "0.1");
    expected.put("c", "0");

    assertEquals(expected, Config.get().getSamplingConfig().serviceRules());
  }

  @Test
  @WithConfig(key = "TRACE_SAMPLE_RATE", value = "0.4", env = true)
  @WithConfig(key = TRACE_SAMPLE_RATE, value = "invalid")
  void skipsAnInvalidSampleRate() {
    assertEquals(0.4, Config.get().getSamplingConfig().traceSampleRate());
  }

  @Test
  @WithConfig(key = TRACE_OTEL_ENABLED, value = "true")
  @WithConfig(
      key = "OTEL_TRACES_SAMPLER",
      value = "parentbased_traceidratio",
      env = true,
      addPrefix = false)
  @WithConfig(key = "OTEL_TRACES_SAMPLER_ARG", value = "0.3", env = true, addPrefix = false)
  void readsTheMappedOpenTelemetrySampler() {
    assertEquals(0.3, Config.get().getSamplingConfig().traceSampleRate());
  }

  @Test
  void exposesTheSettingsWithPropertyOverrides() {
    Properties properties = new Properties();
    properties.setProperty(TRACE_SAMPLE_RATE, "0.7");
    properties.setProperty(TRACE_RATE_LIMIT, "10");

    Config config = Config.get(properties);

    assertEquals(0.7, config.getSamplingConfig().traceSampleRate());
    assertEquals(10, config.getSamplingConfig().traceRateLimit());
    assertNull(Config.get().getSamplingConfig().traceSampleRate());
    assertEquals(100, Config.get().getSamplingConfig().traceRateLimit());
  }
}
