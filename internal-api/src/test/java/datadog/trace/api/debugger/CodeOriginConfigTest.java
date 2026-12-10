package datadog.trace.api.debugger;

import static datadog.config.test.ConfigAssertions.assertRuntimeKeyAtBuildTime;
import static datadog.trace.api.debugger.CodeOriginConfig.CODE_ORIGIN_CONFIG_DESC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.test.TestConfigs;
import datadog.environment.JavaVirtualMachine;
import org.junit.jupiter.api.Test;

class CodeOriginConfigTest {
  @Test
  void readsTheDefaults() {
    CodeOriginConfig config = TestConfigs.create(CODE_ORIGIN_CONFIG_DESC);

    assertEquals(JavaVirtualMachine.isJavaVersionAtLeast(21), config.enabled());
    assertFalse(config.interfaceSupport());
    assertEquals(8, config.maxUserFrames());
  }

  @Test
  void readsConfiguredValues() {
    CodeOriginConfig config =
        TestConfigs.create(
            CODE_ORIGIN_CONFIG_DESC,
            "DD_CODE_ORIGIN_FOR_SPANS_ENABLED",
            "true",
            "DD_CODE_ORIGIN_FOR_SPANS_INTERFACE_SUPPORT",
            "true",
            "DD_CODE_ORIGIN_MAX_USER_FRAMES",
            "20");

    assertTrue(config.enabled());
    assertTrue(config.interfaceSupport());
    assertEquals(20, config.maxUserFrames());
  }

  @Test
  void readsTheSwitchesAtBuildTime() {
    CodeOriginConfig config =
        TestConfigs.builder()
            .buildTime()
            .set("DD_CODE_ORIGIN_FOR_SPANS_ENABLED", "false")
            .set("DD_CODE_ORIGIN_FOR_SPANS_INTERFACE_SUPPORT", "true")
            .build()
            .load(CODE_ORIGIN_CONFIG_DESC);

    assertFalse(config.enabled());
    assertTrue(config.interfaceSupport());
    assertRuntimeKeyAtBuildTime(
        "CodeOriginConfig.maxUserFrames()",
        "DD_CODE_ORIGIN_MAX_USER_FRAMES",
        config::maxUserFrames);
  }
}
