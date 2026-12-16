package datadog.trace.api;

import static datadog.trace.api.config.TracerConfig.PROPAGATION_EXTRACT_LOG_HEADER_NAMES_ENABLED;
import static datadog.trace.api.config.TracerConfig.PROPAGATION_STYLE_EXTRACT;
import static datadog.trace.api.config.TracerConfig.PROPAGATION_STYLE_INJECT;
import static datadog.trace.api.config.TracerConfig.TRACE_BAGGAGE_MAX_BYTES;
import static datadog.trace.api.config.TracerConfig.TRACE_BAGGAGE_MAX_ITEMS;
import static datadog.trace.api.config.TracerConfig.TRACE_BAGGAGE_TAG_KEYS;
import static datadog.trace.api.config.TracerConfig.TRACE_PROPAGATION_BEHAVIOR_EXTRACT;
import static datadog.trace.api.config.TracerConfig.TRACE_PROPAGATION_EXTRACT_FIRST;
import static datadog.trace.api.config.TracerConfig.TRACE_PROPAGATION_STYLE;
import static datadog.trace.api.config.TracerConfig.TRACE_PROPAGATION_STYLE_EXTRACT;
import static datadog.trace.api.config.TracerConfig.TRACE_PROPAGATION_STYLE_INJECT;
import static datadog.trace.api.config.TracerConfig.TRACE_X_DATADOG_TAGS_MAX_LENGTH;
import static java.util.Arrays.asList;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import javax.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;
import org.tabletest.junit.TableTest;

/** Tests that {@link Config} delegates to the trace propagation config group. */
@ExtendWith(WithConfigExtension.class)
class ConfigPropagationTest {
  @Test
  @SuppressWarnings("deprecation")
  @WithConfig(key = "trace.propagation.style.b3.padding.enabled", value = "false")
  @WithConfig(key = TRACE_PROPAGATION_BEHAVIOR_EXTRACT, value = "ignore")
  @WithConfig(key = TRACE_PROPAGATION_EXTRACT_FIRST, value = "true")
  @WithConfig(key = TRACE_X_DATADOG_TAGS_MAX_LENGTH, value = "42")
  @WithConfig(key = TRACE_BAGGAGE_MAX_ITEMS, value = "-1")
  @WithConfig(key = TRACE_BAGGAGE_MAX_BYTES, value = "100")
  @WithConfig(key = TRACE_BAGGAGE_TAG_KEYS, value = "a, b")
  @WithConfig(key = PROPAGATION_EXTRACT_LOG_HEADER_NAMES_ENABLED, value = "true")
  void readsSettingsFromTheGroup() {
    Config config = Config.get();

    assertFalse(config.isTracePropagationStyleB3PaddingEnabled());
    assertEquals(
        TracePropagationBehaviorExtract.IGNORE, config.getTracePropagationBehaviorExtract());
    assertTrue(config.isTracePropagationExtractFirst());
    assertEquals(42, config.getxDatadogTagsMaxLength());
    assertEquals(0, config.getTraceBaggageMaxItems());
    assertEquals(100, config.getTraceBaggageMaxBytes());
    assertEquals(asList("a", "b"), config.getTraceBaggageTagKeys());
    assertTrue(config.isLogExtractHeaderNames());
  }

  @Test
  @SuppressWarnings("deprecation")
  void readsTheDefaults() {
    Config config = Config.get();

    assertTrue(config.isTracePropagationStyleB3PaddingEnabled());
    assertEquals(
        TracePropagationBehaviorExtract.CONTINUE, config.getTracePropagationBehaviorExtract());
    assertFalse(config.isTracePropagationExtractFirst());
    assertEquals(512, config.getxDatadogTagsMaxLength());
    assertEquals(64, config.getTraceBaggageMaxItems());
    assertEquals(8192, config.getTraceBaggageMaxBytes());
    assertEquals(asList("user.id", "session.id", "account.id"), config.getTraceBaggageTagKeys());
    assertFalse(config.isLogExtractHeaderNames());
    assertEquals(
        asList(
            TracePropagationStyle.DATADOG,
            TracePropagationStyle.TRACECONTEXT,
            TracePropagationStyle.BAGGAGE),
        new ArrayList<>(config.getTracePropagationStylesToExtract()));
    assertEquals(
        singletonList(PropagationStyle.DATADOG),
        new ArrayList<>(config.getPropagationStylesToInject()));
    assertTrue(config.isBaggagePropagationEnabled());
  }

  // spotless:off
  @TableTest({
    "scenario                   | deprecatedExtract | style    | extract            | expectedExtract     | expectedWarnings                                ",
    "nothing set                |                   |          |                    | [DATADOG, TRACECONTEXT, BAGGAGE] | []                 ",
    "deprecated converted       | B3                |          |                    | [B3SINGLE, B3MULTI] | [converted]                                     ",
    "deprecated split on spaces | 'B3 Datadog'      |          |                    | [B3SINGLE, B3MULTI, DATADOG] | [converted]                            ",
    "style over deprecated      | B3                | haystack |                    | [HAYSTACK]          | [deprecated overridden]                         ",
    "extract over style         |                   | haystack | b3single           | [B3SINGLE]          | [overridden]                                    ",
    "extract over both          | B3                | haystack | b3single           | [B3SINGLE]          | [overridden, deprecated overridden]             ",
    "extract display names      |                   |          | 'b3 single header' | [B3SINGLE]          | []                                              ",
    "unknown style ignored      |                   |          | 'bogus,datadog'    | [DATADOG]           | [unrecognized]                                  ",
    "only unknown styles        |                   |          | bogus              | [DATADOG, TRACECONTEXT, BAGGAGE] | [unrecognized]     ",
    "blank extract              |                   | haystack | ' '                | [HAYSTACK]          | []                                              "
  })
  // spotless:on
  void appliesTheExtractStylePrecedence(
      @Nullable String deprecatedExtract,
      @Nullable String style,
      @Nullable String extract,
      List<TracePropagationStyle> expectedExtract,
      List<String> expectedWarnings) {
    Logger logger = (Logger) LoggerFactory.getLogger(Config.class);
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    logger.addAppender(appender);
    try {
      Config config =
          config(
              PROPAGATION_STYLE_EXTRACT, deprecatedExtract,
              TRACE_PROPAGATION_STYLE, style,
              TRACE_PROPAGATION_STYLE_EXTRACT, extract);

      assertEquals(expectedExtract, new ArrayList<>(config.getTracePropagationStylesToExtract()));
      assertEquals(expectedWarnings, styleWarnings(appender, "extract"));
    } finally {
      logger.detachAppender(appender);
    }
  }

  @Test
  void appliesTheInjectStylePrecedence() {
    Config deprecated = config(PROPAGATION_STYLE_INJECT, "B3");
    Config style = config(PROPAGATION_STYLE_INJECT, "B3", TRACE_PROPAGATION_STYLE, "tracecontext");
    Config inject =
        config(
            PROPAGATION_STYLE_INJECT, "B3",
            TRACE_PROPAGATION_STYLE, "tracecontext",
            TRACE_PROPAGATION_STYLE_INJECT, "none");

    assertEquals(
        asList(TracePropagationStyle.B3SINGLE, TracePropagationStyle.B3MULTI),
        new ArrayList<>(deprecated.getTracePropagationStylesToInject()));
    assertEquals(
        singletonList(PropagationStyle.B3),
        new ArrayList<>(deprecated.getPropagationStylesToInject()));
    assertEquals(
        singletonList(TracePropagationStyle.TRACECONTEXT),
        new ArrayList<>(style.getTracePropagationStylesToInject()));
    assertEquals(
        singletonList(TracePropagationStyle.NONE),
        new ArrayList<>(inject.getTracePropagationStylesToInject()));
    assertEquals(
        singletonList(TracePropagationStyle.TRACECONTEXT),
        new ArrayList<>(inject.getTracePropagationStylesToExtract()));
  }

  @Test
  void exposesTheSettingsWithPropertyOverrides() {
    Properties properties = new Properties();
    properties.setProperty(TRACE_PROPAGATION_STYLE, "b3multi");

    Config config = Config.get(properties);

    assertEquals("b3multi", config.getPropagationConfig().configuredStyle());
    assertEquals("", Config.get().getPropagationConfig().configuredStyle());
  }

  /** Lists the kinds of the style warnings that mention a setting, in order. */
  private static List<String> styleWarnings(ListAppender<ILoggingEvent> appender, String setting) {
    List<String> warnings = new ArrayList<>();
    for (ILoggingEvent event : appender.list) {
      String message = event.getFormattedMessage();
      if (event.getLevel() != Level.WARN || !message.contains("propagation.style")) {
        continue;
      }
      if (message.contains("Cannot recognize config string value")) {
        warnings.add("unrecognized");
      } else if (!message.contains("." + setting)) {
        continue;
      } else if (message.contains("has been converted")) {
        warnings.add("converted");
      } else if (message.contains("is deprecated and overridden")) {
        warnings.add("deprecated overridden");
      } else if (message.contains("is overridden")) {
        warnings.add("overridden");
      }
    }
    return warnings;
  }

  private static Config config(@Nullable String... namesAndValues) {
    Properties properties = new Properties();
    for (int i = 0; i < namesAndValues.length; i += 2) {
      if (namesAndValues[i + 1] != null) {
        properties.setProperty(namesAndValues[i], namesAndValues[i + 1]);
      }
    }
    return Config.get(properties);
  }
}
