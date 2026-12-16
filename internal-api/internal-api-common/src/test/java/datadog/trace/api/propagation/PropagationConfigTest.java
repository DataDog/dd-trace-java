package datadog.trace.api.propagation;

import static datadog.config.test.ConfigAssertions.assertRuntimeKeyAtBuildTime;
import static datadog.trace.api.TracePropagationBehaviorExtract.CONTINUE;
import static datadog.trace.api.TracePropagationBehaviorExtract.RESTART;
import static datadog.trace.api.propagation.PropagationConfig.PROPAGATION_CONFIG_DESC;
import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.test.TestConfigs;
import datadog.trace.api.TracePropagationBehaviorExtract;
import java.util.List;
import javax.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class PropagationConfigTest {
  @Test
  void readsDeclaredDefaults() {
    PropagationConfig config = TestConfigs.create(PROPAGATION_CONFIG_DESC);

    assertEquals("", config.configuredStyle());
    assertEquals("", config.configuredStyleExtract());
    assertEquals("", config.configuredStyleInject());
    assertEquals("", config.configuredDeprecatedStyleExtract());
    assertEquals("", config.configuredDeprecatedStyleInject());
    assertTrue(config.b3PaddingEnabled());
    assertEquals(CONTINUE, config.behaviorExtract());
    assertFalse(config.extractFirst());
    assertEquals(512, config.xDatadogTagsMaxLength());
    assertEquals(64, config.baggageMaxItems());
    assertEquals(8192, config.baggageMaxBytes());
    assertEquals(asList("user.id", "session.id", "account.id"), config.baggageTagKeys());
    assertFalse(config.logExtractHeaderNamesEnabled());
  }

  @Test
  void readsConfiguredValues() {
    PropagationConfig config =
        TestConfigs.builder()
            .set("DD_TRACE_PROPAGATION_STYLE", "datadog, b3multi")
            .set("DD_TRACE_PROPAGATION_STYLE_EXTRACT", "tracecontext")
            .set("DD_TRACE_PROPAGATION_STYLE_INJECT", "b3 single header")
            .set("DD_PROPAGATION_STYLE_EXTRACT", "B3 Datadog")
            .set("DD_PROPAGATION_STYLE_INJECT", "Datadog")
            .set("DD_TRACE_PROPAGATION_STYLE_B3_PADDING_ENABLED", "false")
            .set("DD_TRACE_PROPAGATION_BEHAVIOR_EXTRACT", "restart")
            .set("DD_TRACE_PROPAGATION_EXTRACT_FIRST", "1")
            .set("DD_TRACE_X_DATADOG_TAGS_MAX_LENGTH", "128")
            .set("DD_TRACE_BAGGAGE_MAX_ITEMS", "3")
            .set("DD_TRACE_BAGGAGE_MAX_BYTES", "256")
            .set("DD_TRACE_BAGGAGE_TAG_KEYS", "*")
            .set("DD_PROPAGATION_EXTRACT_LOG_HEADER_NAMES_ENABLED", "TRUE")
            .build()
            .load(PROPAGATION_CONFIG_DESC);

    assertEquals("datadog, b3multi", config.configuredStyle());
    assertEquals("tracecontext", config.configuredStyleExtract());
    assertEquals("b3 single header", config.configuredStyleInject());
    assertEquals("B3 Datadog", config.configuredDeprecatedStyleExtract());
    assertEquals("Datadog", config.configuredDeprecatedStyleInject());
    assertFalse(config.b3PaddingEnabled());
    assertEquals(RESTART, config.behaviorExtract());
    assertTrue(config.extractFirst());
    assertEquals(128, config.xDatadogTagsMaxLength());
    assertEquals(3, config.baggageMaxItems());
    assertEquals(256, config.baggageMaxBytes());
    assertEquals(asList("*"), config.baggageTagKeys());
    assertTrue(config.logExtractHeaderNamesEnabled());
  }

  @TableTest({
    "scenario   | value   | expected",
    "unset      |         | CONTINUE",
    "lower case | ignore  | IGNORE  ",
    "upper case | RESTART | RESTART ",
    "invalid    | test    | CONTINUE",
    "blank      | ' '     | CONTINUE"
  })
  void fallsBackToContinueForAnInvalidBehavior(
      @Nullable String value, TracePropagationBehaviorExtract expected) {
    PropagationConfig config =
        TestConfigs.create(PROPAGATION_CONFIG_DESC, "DD_TRACE_PROPAGATION_BEHAVIOR_EXTRACT", value);

    assertEquals(expected, config.behaviorExtract());
  }

  @TableTest({
    "scenario | items | bytes | expectedItems | expectedBytes",
    "default  |       |       | 64            | 8192         ",
    "zero     | 0     | 0     | 0             | 0            ",
    "positive | 10    | 100   | 10            | 100          ",
    "negative | -1    | -100  | 0             | 0            ",
    "invalid  | many  | lots  | 64            | 8192         "
  })
  void disablesTheBaggageForNegativeLimits(
      @Nullable String items, @Nullable String bytes, int expectedItems, int expectedBytes) {
    PropagationConfig config =
        TestConfigs.builder()
            .set("DD_TRACE_BAGGAGE_MAX_ITEMS", items)
            .set("DD_TRACE_BAGGAGE_MAX_BYTES", bytes)
            .build()
            .load(PROPAGATION_CONFIG_DESC);

    assertEquals(expectedItems, config.baggageMaxItems());
    assertEquals(expectedBytes, config.baggageMaxBytes());
  }

  @TableTest({
    "scenario        | value     | expected  ",
    "single          | user.id   | [user.id] ",
    "trimmed         | ' a , b ' | [a, b]    ",
    "empty item kept | 'a,,b'    | [a, '', b]",
    "space not split | 'a b'     | ['a b']   ",
    "case kept       | User.Id   | [User.Id] ",
    "duplicates kept | 'a,a'     | [a, a]    ",
    "blank           | ' '       | []        "
  })
  void parsesTheBaggageTagKeys(String value, List<String> expected) {
    PropagationConfig config =
        TestConfigs.create(PROPAGATION_CONFIG_DESC, "DD_TRACE_BAGGAGE_TAG_KEYS", value);

    assertEquals(expected, config.baggageTagKeys());
  }

  @Test
  void readsAnEmptyBaggageTagKeysAsNoKey() {
    PropagationConfig config =
        TestConfigs.create(PROPAGATION_CONFIG_DESC, "DD_TRACE_BAGGAGE_TAG_KEYS", "");

    assertEquals(emptyList(), config.baggageTagKeys());
  }

  @TableTest({
    "scenario   | value   | expected",
    "true       | true    | true    ",
    "numeric    | 0       | false   ",
    "upper case | FALSE   | false   ",
    "invalid    | perhaps | true    "
  })
  void readsTheB3Padding(String value, boolean expected) {
    PropagationConfig config =
        TestConfigs.create(
            PROPAGATION_CONFIG_DESC, "DD_TRACE_PROPAGATION_STYLE_B3_PADDING_ENABLED", value);

    assertEquals(expected, config.b3PaddingEnabled());
  }

  @Test
  void readsNoRuntimeKeyFromABuildTimeConfig() {
    PropagationConfig config =
        TestConfigs.builder()
            .set("DD_TRACE_PROPAGATION_STYLE", "b3multi")
            .set("DD_TRACE_BAGGAGE_MAX_ITEMS", "-1")
            .buildTime()
            .build()
            .load(PROPAGATION_CONFIG_DESC);

    assertRuntimeKeyAtBuildTime(
        "PropagationConfig.configuredStyle()",
        "DD_TRACE_PROPAGATION_STYLE",
        config::configuredStyle);
    assertRuntimeKeyAtBuildTime(
        "PropagationConfig.behaviorExtract()",
        "DD_TRACE_PROPAGATION_BEHAVIOR_EXTRACT",
        config::behaviorExtract);
    assertRuntimeKeyAtBuildTime(
        "PropagationConfig.configuredBaggageMaxItems()",
        "DD_TRACE_BAGGAGE_MAX_ITEMS",
        config::baggageMaxItems);
    assertRuntimeKeyAtBuildTime(
        "PropagationConfig.logExtractHeaderNamesEnabled()",
        "DD_PROPAGATION_EXTRACT_LOG_HEADER_NAMES_ENABLED",
        config::logExtractHeaderNamesEnabled);
  }
}
