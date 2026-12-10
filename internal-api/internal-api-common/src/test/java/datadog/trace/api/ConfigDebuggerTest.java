package datadog.trace.api;

import static datadog.trace.api.config.DebuggerConfig.DEBUGGER_EXCEPTION_ENABLED;
import static datadog.trace.api.config.DebuggerConfig.DEBUGGER_EXCEPTION_MAX_CAPTURED_FRAMES;
import static datadog.trace.api.config.DebuggerConfig.DISTRIBUTED_DEBUGGER_ENABLED;
import static datadog.trace.api.config.DebuggerConfig.EXCEPTION_REPLAY_ENABLED;
import static datadog.trace.api.config.DebuggerConfig.THIRD_PARTY_EXCLUDES;
import static datadog.trace.api.config.DebuggerConfig.THIRD_PARTY_SHADING_IDENTIFIERS;
import static datadog.trace.api.config.TraceInstrumentationConfig.CODE_ORIGIN_FOR_SPANS_ENABLED;
import static datadog.trace.api.config.TraceInstrumentationConfig.CODE_ORIGIN_MAX_USER_FRAMES;
import static java.util.Collections.singleton;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Tests that {@link Config} delegates to the Exception Replay, Code Origin, distributed debugger
 * and third-party library groups.
 */
@ExtendWith(WithConfigExtension.class)
class ConfigDebuggerTest {
  @Test
  @SuppressWarnings("deprecation")
  @WithConfig(key = EXCEPTION_REPLAY_ENABLED, value = "true")
  @WithConfig(key = DEBUGGER_EXCEPTION_MAX_CAPTURED_FRAMES, value = "5")
  @WithConfig(key = CODE_ORIGIN_FOR_SPANS_ENABLED, value = "true")
  @WithConfig(key = CODE_ORIGIN_MAX_USER_FRAMES, value = "20")
  @WithConfig(key = DISTRIBUTED_DEBUGGER_ENABLED, value = "true")
  @WithConfig(key = THIRD_PARTY_EXCLUDES, value = "com.example")
  @WithConfig(key = THIRD_PARTY_SHADING_IDENTIFIERS, value = "relocated")
  void readsSettingsFromTheGroups() {
    Config config = Config.get();

    assertTrue(config.isDebuggerExceptionEnabled());
    assertEquals(5, config.getDebuggerExceptionMaxCapturedFrames());
    assertTrue(config.isDebuggerCodeOriginEnabled());
    assertEquals(20, config.getDebuggerCodeOriginMaxUserFrames());
    assertTrue(config.isDistributedDebuggerEnabled());
    assertEquals(singleton("com.example"), config.getThirdPartyExcludes());
    assertEquals(singleton("relocated"), config.getThirdPartyShadingIdentifiers());
  }

  @Test
  void exposesTheSettingsWithPropertyOverrides() {
    Properties properties = new Properties();
    properties.setProperty(EXCEPTION_REPLAY_ENABLED, "true");
    properties.setProperty(CODE_ORIGIN_FOR_SPANS_ENABLED, "false");
    properties.setProperty(DISTRIBUTED_DEBUGGER_ENABLED, "true");

    Config config = Config.get(properties);

    assertTrue(config.getExceptionReplayConfig().enabled());
    assertFalse(config.getCodeOriginConfig().enabled());
    assertTrue(config.getDistributedDebuggerConfig().enabled());
    assertFalse(Config.get().getExceptionReplayConfig().enabled());
  }

  @Test
  @WithConfig(key = EXCEPTION_REPLAY_ENABLED, value = "false")
  void tellsAKeyIsExplicitlyDisabledThroughAnAlias() {
    assertTrue(Config.isExplicitlyDisabled(DEBUGGER_EXCEPTION_ENABLED, EXCEPTION_REPLAY_ENABLED));
    assertFalse(Config.isExplicitlyDisabled(DEBUGGER_EXCEPTION_ENABLED));
  }

  @Test
  @WithConfig(key = DEBUGGER_EXCEPTION_ENABLED, value = "true")
  void doesNotTellAnEnabledOrUnsetKeyIsExplicitlyDisabled() {
    assertFalse(Config.isExplicitlyDisabled(DEBUGGER_EXCEPTION_ENABLED, EXCEPTION_REPLAY_ENABLED));
    assertFalse(Config.isExplicitlyDisabled(DISTRIBUTED_DEBUGGER_ENABLED));
  }
}
