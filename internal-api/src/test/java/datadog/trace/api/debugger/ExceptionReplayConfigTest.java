package datadog.trace.api.debugger;

import static datadog.config.test.ConfigAssertions.assertRuntimeKeyAtBuildTime;
import static datadog.trace.api.debugger.ExceptionReplayConfig.EXCEPTION_REPLAY_CONFIG_DESC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.test.TestConfigs;
import javax.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class ExceptionReplayConfigTest {
  @Test
  void readsTheDeclaredDefaults() {
    ExceptionReplayConfig config = TestConfigs.create(EXCEPTION_REPLAY_CONFIG_DESC);

    assertFalse(config.enabled());
    assertEquals(100, config.maxExceptionPerSecond());
    assertFalse(config.onlyLocalRoot());
    assertEquals(3, config.maxCapturedFrames());
    assertEquals(3600, config.captureInterval());
    assertTrue(config.captureIntermediateSpansEnabled());
  }

  @Test
  void readsConfiguredValues() {
    ExceptionReplayConfig config =
        TestConfigs.create(
            EXCEPTION_REPLAY_CONFIG_DESC,
            "DD_EXCEPTION_DEBUGGING_ENABLED",
            "true",
            "DD_EXCEPTION_REPLAY_MAX_EXCEPTION_ANALYSIS_LIMIT",
            "10",
            "DD_INTERNAL_EXCEPTION_REPLAY_ONLY_LOCAL_ROOT",
            "true",
            "DD_EXCEPTION_REPLAY_MAX_FRAMES_TO_CAPTURE",
            "5",
            "DD_EXCEPTION_REPLAY_CAPTURE_INTERVAL_SECONDS",
            "60",
            "DD_EXCEPTION_REPLAY_CAPTURE_INTERMEDIATE_SPANS_ENABLED",
            "false");

    assertTrue(config.enabled());
    assertEquals(10, config.maxExceptionPerSecond());
    assertTrue(config.onlyLocalRoot());
    assertEquals(5, config.maxCapturedFrames());
    assertEquals(60, config.captureInterval());
    assertFalse(config.captureIntermediateSpansEnabled());
  }

  @TableTest({
    "scenario                | debugging | replay | expected",
    "default                 |           |        | false   ",
    "key                     | true      |        | true    ",
    "replay alias            |           | true   | true    ",
    "key wins over the alias | false     | true   | false   "
  })
  void readsTheSwitch(@Nullable String debugging, @Nullable String replay, boolean expected) {
    ExceptionReplayConfig config =
        TestConfigs.create(
            EXCEPTION_REPLAY_CONFIG_DESC,
            "DD_EXCEPTION_DEBUGGING_ENABLED",
            debugging,
            "DD_EXCEPTION_REPLAY_ENABLED",
            replay);

    assertEquals(expected, config.enabled());
  }

  @TableTest({
    "scenario                | frames | legacyFrames | expected",
    "default                 |        |              | 3       ",
    "legacy alias            |        | 7            | 7       ",
    "key wins over the alias | 5      | 7            | 5       "
  })
  void readsTheMaxCapturedFrames(
      @Nullable String frames, @Nullable String legacyFrames, int expected) {
    ExceptionReplayConfig config =
        TestConfigs.create(
            EXCEPTION_REPLAY_CONFIG_DESC,
            "DD_EXCEPTION_REPLAY_MAX_FRAMES_TO_CAPTURE",
            frames,
            "DD_EXCEPTION_REPLAY_CAPTURE_MAX_FRAMES",
            legacyFrames);

    assertEquals(expected, config.maxCapturedFrames());
  }

  @Test
  void holdsOnlyRuntimeSettings() {
    ExceptionReplayConfig config =
        TestConfigs.builder().buildTime().build().load(EXCEPTION_REPLAY_CONFIG_DESC);

    assertRuntimeKeyAtBuildTime(
        "ExceptionReplayConfig.enabled()", "DD_EXCEPTION_DEBUGGING_ENABLED", config::enabled);
  }
}
