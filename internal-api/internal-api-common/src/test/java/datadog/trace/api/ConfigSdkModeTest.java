package datadog.trace.api;

import static datadog.trace.api.ConfigDefaults.DEFAULT_AGENT_WRITER_TYPE;
import static datadog.trace.api.config.GeneralConfig.SDK_MODE;
import static datadog.trace.api.config.GeneralConfig.TRACE_OTEL_SEMANTICS_ENABLED;
import static datadog.trace.api.config.OtlpConfig.TRACE_OTEL_EXPORTER;
import static datadog.trace.api.config.TracerConfig.ENABLE_TRACE_AGENT_V05;
import static datadog.trace.api.config.TracerConfig.TRACE_AGENT_PROTOCOL_VERSION;
import static datadog.trace.api.config.TracerConfig.WRITER_TYPE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import datadog.trace.bootstrap.config.provider.ConfigProvider;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;

@ExtendWith(WithConfigExtension.class)
class ConfigSdkModeTest {

  private static final String OTLP_WRITER = "OtlpWriter";

  @Test
  @WithConfig(key = SDK_MODE, value = "otel")
  void otelModeDefaultsReportDefaultOrigin() throws ReflectiveOperationException {
    ConfigCollector.get().collect();

    Config config = newConfig();
    Map<ConfigOrigin, Map<String, ConfigSetting>> collected = ConfigCollector.get().collect();
    Map<String, ConfigSetting> latest = latestSettings(collected);

    assertEquals(SdkMode.OTEL, config.getSdkMode());
    for (String key :
        new String[] {
          "DD_TRACE_OTEL_ENABLED",
          "DD_TRACE_OTEL_SEMANTICS_ENABLED",
          "DD_METRICS_OTEL_ENABLED",
          "DD_LOGS_OTEL_ENABLED"
        }) {
      assertEquals("true", latest.get(key).stringValue(), key);
      assertEquals(ConfigOrigin.DEFAULT, latest.get(key).origin, key);
    }
    assertEquals("otlp", latest.get("OTEL_TRACES_EXPORTER").stringValue());
    assertEquals(ConfigOrigin.DEFAULT, latest.get("OTEL_TRACES_EXPORTER").origin);
    assertFalse(
        collected
            .getOrDefault(ConfigOrigin.CALCULATED, new HashMap<>())
            .containsKey("trace.otel.exporter"));
    assertFalse(
        collected
            .getOrDefault(ConfigOrigin.CALCULATED, new HashMap<>())
            .containsKey("writer.type"));
  }

  @Test
  @WithConfig(key = SDK_MODE, value = "otel")
  @WithConfig(key = "DD_TRACE_OTEL_ENABLED", value = "true", env = true, addPrefix = false)
  @WithConfig(
      key = "DD_TRACE_OTEL_SEMANTICS_ENABLED",
      value = "true",
      env = true,
      addPrefix = false)
  @WithConfig(key = "DD_METRICS_OTEL_ENABLED", value = "true", env = true, addPrefix = false)
  @WithConfig(key = "DD_LOGS_OTEL_ENABLED", value = "true", env = true, addPrefix = false)
  @WithConfig(key = "OTEL_TRACES_EXPORTER", value = "otlp", env = true, addPrefix = false)
  void explicitSettingsKeepEnvOrigin() throws ReflectiveOperationException {
    ConfigCollector.get().collect();

    newConfig();
    Map<String, ConfigSetting> latest = latestSettings(ConfigCollector.get().collect());

    for (String key :
        new String[] {
          "DD_TRACE_OTEL_ENABLED",
          "DD_TRACE_OTEL_SEMANTICS_ENABLED",
          "DD_METRICS_OTEL_ENABLED",
          "DD_LOGS_OTEL_ENABLED",
          "OTEL_TRACES_EXPORTER"
        }) {
      assertEquals(ConfigOrigin.ENV, latest.get(key).origin, key);
    }
  }

  @Test
  @WithConfig(key = SDK_MODE, value = "otel")
  @WithConfig(key = "DD_TRACE_OTEL_ENABLED", value = "false", env = true, addPrefix = false)
  void explicitTracingApiFalseKeepsOtlpExport() throws ReflectiveOperationException {
    Config config = newConfig();

    assertFalse(config.isTraceOtelEnabled());
    assertTrue(config.isTraceOtlpExporterEnabled());
    assertTrue(config.isTraceOtelSemanticsEnabled());
    assertEquals(OTLP_WRITER, config.getWriterType());
  }

  @Test
  @WithConfig(key = SDK_MODE, value = "otel")
  @WithConfig(
      key = "DD_TRACE_OTEL_SEMANTICS_ENABLED",
      value = "false",
      env = true,
      addPrefix = false)
  void explicitSemanticsFalseKeepsOtlpWithDatadogSemantics() throws ReflectiveOperationException {
    Config config = newConfig();

    assertFalse(config.isTraceOtelSemanticsEnabled());
    assertTrue(config.isTraceOtlpExporterEnabled());
    assertEquals(OTLP_WRITER, config.getWriterType());
  }

  @Test
  @WithConfig(key = SDK_MODE, value = "otel")
  @WithConfig(key = "OTEL_TRACES_EXPORTER", value = "none", env = true, addPrefix = false)
  void tracesExporterNoneDisablesTracing() throws ReflectiveOperationException {
    Config config = newConfig();

    assertFalse(config.isTraceEnabled());
  }

  @Test
  @WithConfig(key = SDK_MODE, value = "otel")
  @WithConfig(
      key = "OTEL_EXPORTER_OTLP_TRACES_ENDPOINT",
      value = "http://collector:4318/v1/traces",
      env = true,
      addPrefix = false)
  void tracesEndpointIsMappedWhenModeDefaultsTheExporter() throws ReflectiveOperationException {
    ConfigCollector.get().collect();

    Config config = newConfig();
    Map<String, ConfigSetting> latest = latestSettings(ConfigCollector.get().collect());

    assertEquals("http://collector:4318/v1/traces", config.getOtlpTracesEndpoint());
    assertEquals(OTLP_WRITER, config.getWriterType());
    assertEquals("otlp", latest.get("OTEL_TRACES_EXPORTER").stringValue());
    assertEquals(ConfigOrigin.DEFAULT, latest.get("OTEL_TRACES_EXPORTER").origin);
  }

  @Test
  @WithConfig(key = SDK_MODE, value = "otel")
  void selfMonitoringDefaultsTrueInOtelMode() throws ReflectiveOperationException {
    Config config = newConfig();

    assertTrue(config.isTraceOtelSdkSelfMonitoringMetricsEnabled());
    assertTrue(config.isOtelSdkSelfMonitoringMetricsActive());
  }

  @Test
  @WithConfig(key = SDK_MODE, value = "otel")
  @WithConfig(key = "DD_METRICS_OTEL_ENABLED", value = "false", env = true, addPrefix = false)
  void selfMonitoringInactiveWhenMetricsOff() throws ReflectiveOperationException {
    Config config = newConfig();

    assertTrue(config.isTraceOtelSdkSelfMonitoringMetricsEnabled());
    assertFalse(config.isOtelSdkSelfMonitoringMetricsActive());
  }

  @Test
  @WithConfig(key = SDK_MODE, value = "otel")
  @WithConfig(key = "OTEL_SDK_DISABLED", value = "true", env = true, addPrefix = false)
  void selfMonitoringInactiveWhenSdkDisabled() throws ReflectiveOperationException {
    Config config = newConfig();

    assertFalse(config.isOtelSdkSelfMonitoringMetricsActive());
  }

  @Test
  void datadogModeKeepsDefaultsWhenUnset() throws ReflectiveOperationException {
    assertDatadogModeDefaults();
  }

  @Test
  @WithConfig(key = SDK_MODE, value = "datadog")
  void datadogModeKeepsDefaults() throws ReflectiveOperationException {
    assertDatadogModeDefaults();
  }

  @Test
  @WithConfig(key = TRACE_OTEL_SEMANTICS_ENABLED, value = "true")
  void semanticsWithoutModeStillReportsCalculatedExporter() throws ReflectiveOperationException {
    ConfigCollector.get().collect();

    Config config = newConfig();
    Map<String, ConfigSetting> calculated =
        ConfigCollector.get().collect().get(ConfigOrigin.CALCULATED);

    assertEquals(SdkMode.DATADOG, config.getSdkMode());
    assertEquals("otlp", calculated.get("trace.otel.exporter").stringValue());
    assertEquals(OTLP_WRITER, config.getWriterType());
    assertNull(calculated.get("writer.type"));
  }

  @Test
  @WithConfig(key = SDK_MODE, value = "otel")
  @WithConfig(key = TRACE_AGENT_PROTOCOL_VERSION, value = "1.0")
  void protocolVersionIgnoredInOtelMode() throws ReflectiveOperationException {
    ListAppender<ILoggingEvent> appender = attachAppender();

    try {
      Config config = newConfig();

      assertEquals(ProtocolVersion.V0_4, config.getProtocolVersion());
      assertEquals(OTLP_WRITER, config.getWriterType());
      List<ILoggingEvent> warnings = warnings(appender);
      assertEquals(1, warnings.size());
      assertTrue(warnings.get(0).getFormattedMessage().contains("DD_TRACE_AGENT_PROTOCOL_VERSION"));
      assertTrue(warnings.get(0).getFormattedMessage().contains("DD_SDK_MODE"));
    } finally {
      detachAppender(appender);
    }
  }

  @Test
  @WithConfig(key = SDK_MODE, value = "otel")
  @WithConfig(key = ENABLE_TRACE_AGENT_V05, value = "true")
  void v05FlagIgnoredInOtelMode() throws ReflectiveOperationException {
    ListAppender<ILoggingEvent> appender = attachAppender();

    try {
      Config config = newConfig();

      assertEquals(ProtocolVersion.V0_4, config.getProtocolVersion());
      List<ILoggingEvent> warnings = warnings(appender);
      assertEquals(1, warnings.size());
      assertTrue(warnings.get(0).getFormattedMessage().contains("DD_TRACE_AGENT_V0_5_ENABLED"));
    } finally {
      detachAppender(appender);
    }
  }

  @Test
  @WithConfig(key = TRACE_AGENT_PROTOCOL_VERSION, value = "1.0")
  void protocolVersionHonoredInDatadogMode() throws ReflectiveOperationException {
    ListAppender<ILoggingEvent> appender = attachAppender();

    try {
      Config config = newConfig();

      assertEquals(ProtocolVersion.V1_0, config.getProtocolVersion());
      assertTrue(warnings(appender).isEmpty());
    } finally {
      detachAppender(appender);
    }
  }

  @Test
  @WithConfig(key = SDK_MODE, value = "otel")
  @WithConfig(key = "OTEL_SDK_DISABLED", value = "true", env = true, addPrefix = false)
  @WithConfig(key = "DD_TRACE_ENABLED", value = "true", env = true, addPrefix = false)
  void sdkDisabledWithTraceEnabledWarnsInOtelMode() throws ReflectiveOperationException {
    ListAppender<ILoggingEvent> appender = attachAppender();

    try {
      newConfig();

      List<ILoggingEvent> warnings = warnings(appender);
      assertEquals(1, warnings.size());
      String message = warnings.get(0).getFormattedMessage();
      assertTrue(message.contains("OTEL_SDK_DISABLED"));
      assertTrue(message.contains("DD_TRACE_ENABLED"));
      assertTrue(message.contains("over OTLP"));
      assertTrue(message.contains("OpenTelemetry semantics"));
    } finally {
      detachAppender(appender);
    }
  }

  @Test
  @WithConfig(key = "OTEL_SDK_DISABLED", value = "true", env = true, addPrefix = false)
  @WithConfig(key = "DD_TRACE_ENABLED", value = "true", env = true, addPrefix = false)
  void sdkDisabledWithTraceEnabledSilentInDatadogMode() throws ReflectiveOperationException {
    ListAppender<ILoggingEvent> appender = attachAppender();

    try {
      newConfig();

      assertTrue(warnings(appender).isEmpty());
    } finally {
      detachAppender(appender);
    }
  }

  @Test
  @WithConfig(key = SDK_MODE, value = "otel")
  @WithConfig(key = "OTEL_SDK_DISABLED", value = "true", env = true, addPrefix = false)
  void sdkDisabledAloneDisablesEverything() throws ReflectiveOperationException {
    ListAppender<ILoggingEvent> appender = attachAppender();

    try {
      Config config = newConfig();

      assertFalse(config.isTraceEnabled());
      assertTrue(warnings(appender).isEmpty());
    } finally {
      detachAppender(appender);
    }
  }

  @Test
  @WithConfig(key = SDK_MODE, value = "otel")
  @WithConfig(key = "DD_LOGS_OTEL_ENABLED", value = "false", env = true, addPrefix = false)
  void explicitLogsFalseKeepsTheOtherSignals() throws ReflectiveOperationException {
    Config config = newConfig();

    assertFalse(config.isLogsOtelEnabled());
    assertTrue(config.isMetricsOtelEnabled());
    assertTrue(config.isTraceOtelEnabled());
    assertTrue(config.isTraceOtlpExporterEnabled());
  }

  @Test
  @WithConfig(key = SDK_MODE, value = "otel")
  @WithConfig(key = "DD_TRACE_OTEL_ENABLED", value = "false", env = true, addPrefix = false)
  @WithConfig(
      key = "OTEL_EXPORTER_OTLP_TRACES_ENDPOINT",
      value = "http://collector:4318/v1/traces",
      env = true,
      addPrefix = false)
  void tracesEndpointIsMappedWhenTracingApiIsOff() throws ReflectiveOperationException {
    Config config = newConfig();

    assertEquals("http://collector:4318/v1/traces", config.getOtlpTracesEndpoint());
    assertEquals(OTLP_WRITER, config.getWriterType());
  }

  @Test
  @WithConfig(key = SDK_MODE, value = "otel")
  @WithConfig(key = "DD_TRACE_OTEL_ENABLED", value = "false", env = true, addPrefix = false)
  @WithConfig(key = "OTEL_TRACES_EXPORTER", value = "none", env = true, addPrefix = false)
  void tracesExporterNoneDisablesTracingWhenTracingApiIsOff() throws ReflectiveOperationException {
    Config config = newConfig();

    assertFalse(config.isTraceEnabled());
  }

  @Test
  @WithConfig(key = SDK_MODE, value = "otel")
  @WithConfig(key = "DD_TRACE_OTEL_ENABLED", value = "false", env = true, addPrefix = false)
  @WithConfig(key = "DD_METRICS_OTEL_ENABLED", value = "false", env = true, addPrefix = false)
  @WithConfig(key = "DD_LOGS_OTEL_ENABLED", value = "false", env = true, addPrefix = false)
  @WithConfig(
      key = "OTEL_EXPORTER_OTLP_TRACES_ENDPOINT",
      value = "http://collector:4318/v1/traces",
      env = true,
      addPrefix = false)
  void tracesSettingsAreMappedWhenAllSignalsAreOff() throws ReflectiveOperationException {
    ConfigCollector.get().collect();

    Config config = newConfig();
    Map<String, ConfigSetting> latest = latestSettings(ConfigCollector.get().collect());

    assertEquals("http://collector:4318/v1/traces", config.getOtlpTracesEndpoint());
    assertEquals(OTLP_WRITER, config.getWriterType());
    assertEquals("otlp", latest.get("OTEL_TRACES_EXPORTER").stringValue());
    assertEquals(ConfigOrigin.DEFAULT, latest.get("OTEL_TRACES_EXPORTER").origin);
  }

  @Test
  @WithConfig(key = SDK_MODE, value = "otel")
  @WithConfig(key = "DD_TRACE_OTEL_ENABLED", value = "false", env = true, addPrefix = false)
  @WithConfig(key = "DD_METRICS_OTEL_ENABLED", value = "false", env = true, addPrefix = false)
  @WithConfig(key = "DD_LOGS_OTEL_ENABLED", value = "false", env = true, addPrefix = false)
  @WithConfig(key = "OTEL_TRACES_EXPORTER", value = "none", env = true, addPrefix = false)
  void tracesExporterNoneIsReportedWhenAllSignalsAreOff() throws ReflectiveOperationException {
    ConfigCollector.get().collect();

    Config config = newConfig();
    Map<String, ConfigSetting> latest = latestSettings(ConfigCollector.get().collect());

    assertFalse(config.isTraceEnabled());
    assertEquals("none", latest.get("OTEL_TRACES_EXPORTER").stringValue());
    assertEquals(ConfigOrigin.ENV, latest.get("OTEL_TRACES_EXPORTER").origin);
  }

  @Test
  @WithConfig(key = SDK_MODE, value = "otel")
  @WithConfig(key = TRACE_AGENT_PROTOCOL_VERSION, value = "0.4")
  void explicitProtocolVersionIsAlsoIgnoredInOtelMode() throws ReflectiveOperationException {
    ListAppender<ILoggingEvent> appender = attachAppender();

    try {
      Config config = newConfig();

      assertEquals(ProtocolVersion.V0_4, config.getProtocolVersion());
      assertEquals(1, warnings(appender).size());
    } finally {
      detachAppender(appender);
    }
  }

  @Test
  @WithConfig(key = SDK_MODE, value = "otel")
  @WithConfig(key = TRACE_AGENT_PROTOCOL_VERSION, value = "1.0")
  void protocolVersionDefaultIsStillReportedInOtelMode() throws ReflectiveOperationException {
    ConfigCollector.get().collect();

    newConfig();
    ConfigSetting protocolDefault = null;
    for (ConfigSetting setting :
        ConfigCollector.get()
            .collect()
            .getOrDefault(ConfigOrigin.DEFAULT, Collections.emptyMap())
            .values()) {
      if ("DD_TRACE_AGENT_PROTOCOL_VERSION".equals(setting.key)) {
        protocolDefault = setting;
      }
    }

    assertEquals("0.4", protocolDefault.stringValue());
  }

  @Test
  @WithConfig(key = SDK_MODE, value = "otel")
  @WithConfig(key = TRACE_AGENT_PROTOCOL_VERSION, value = "1.0")
  @WithConfig(key = ENABLE_TRACE_AGENT_V05, value = "true")
  void v05FlagIsIgnoredAlongsideProtocolOneInOtelMode() throws ReflectiveOperationException {
    ListAppender<ILoggingEvent> appender = attachAppender();

    try {
      Config config = newConfig();

      assertEquals(ProtocolVersion.V0_4, config.getProtocolVersion());
      List<ILoggingEvent> warnings = warnings(appender);
      assertEquals(2, warnings.size());
      assertTrue(warnings.get(0).getFormattedMessage().contains("DD_TRACE_AGENT_PROTOCOL_VERSION"));
      assertTrue(warnings.get(1).getFormattedMessage().contains("DD_TRACE_AGENT_V0_5_ENABLED"));
    } finally {
      detachAppender(appender);
    }
  }

  @Test
  @WithConfig(key = SDK_MODE, value = "otel")
  @WithConfig(key = "OTEL_SDK_DISABLED", value = "true", env = true, addPrefix = false)
  @WithConfig(key = "DD_TRACE_ENABLED", value = "true", env = true, addPrefix = false)
  @WithConfig(
      key = "DD_TRACE_OTEL_SEMANTICS_ENABLED",
      value = "false",
      env = true,
      addPrefix = false)
  void sdkDisabledWithTraceEnabledWarnsAboutDatadogSemanticsInOtelMode()
      throws ReflectiveOperationException {
    ListAppender<ILoggingEvent> appender = attachAppender();

    try {
      newConfig();

      List<ILoggingEvent> warnings = warnings(appender);
      assertEquals(1, warnings.size());
      String message = warnings.get(0).getFormattedMessage();
      assertTrue(message.contains("over OTLP"));
      assertTrue(message.contains("Datadog semantics"));
    } finally {
      detachAppender(appender);
    }
  }

  @Test
  @WithConfig(key = SDK_MODE, value = "otel")
  @WithConfig(key = "OTEL_SDK_DISABLED", value = "true", env = true, addPrefix = false)
  @WithConfig(key = "DD_TRACE_ENABLED", value = "true", env = true, addPrefix = false)
  @WithConfig(
      key = "DD_TRACE_OTEL_SEMANTICS_ENABLED",
      value = "false",
      env = true,
      addPrefix = false)
  @WithConfig(key = "DD_WRITER_TYPE", value = "DDAgentWriter", env = true, addPrefix = false)
  void sdkDisabledWithTraceEnabledWarnsAboutTheDatadogProtocolInOtelMode()
      throws ReflectiveOperationException {
    ListAppender<ILoggingEvent> appender = attachAppender();

    try {
      newConfig();

      List<ILoggingEvent> warnings = warnings(appender);
      assertEquals(1, warnings.size());
      String message = warnings.get(0).getFormattedMessage();
      assertTrue(message.contains("with the Datadog protocol"));
      assertTrue(message.contains("Datadog semantics"));
    } finally {
      detachAppender(appender);
    }
  }

  private static ListAppender<ILoggingEvent> attachAppender() {
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    ((Logger) LoggerFactory.getLogger(Config.class)).addAppender(appender);
    return appender;
  }

  private static void detachAppender(ListAppender<ILoggingEvent> appender) {
    ((Logger) LoggerFactory.getLogger(Config.class)).detachAppender(appender);
  }

  private static List<ILoggingEvent> warnings(ListAppender<ILoggingEvent> appender) {
    List<ILoggingEvent> warnings = new ArrayList<>();
    for (ILoggingEvent event : appender.list) {
      if (event.getLevel() == Level.WARN) {
        warnings.add(event);
      }
    }
    return warnings;
  }

  private static void assertDatadogModeDefaults() throws ReflectiveOperationException {
    ConfigCollector.get().collect();

    Config config = newConfig();
    Map<String, ConfigSetting> calculated =
        ConfigCollector.get()
            .collect()
            .getOrDefault(ConfigOrigin.CALCULATED, Collections.emptyMap());

    assertEquals(SdkMode.DATADOG, config.getSdkMode());
    assertFalse(config.isTraceOtelEnabled());
    assertFalse(config.isMetricsOtelEnabled());
    assertFalse(config.isLogsOtelEnabled());
    assertFalse(config.isTraceOtelSemanticsEnabled());
    assertFalse(config.isTraceOtlpExporterEnabled());
    assertFalse(config.isTraceOtelSdkSelfMonitoringMetricsEnabled());
    assertEquals(DEFAULT_AGENT_WRITER_TYPE, config.getWriterType());
    assertNull(calculated.get(WRITER_TYPE));
    assertNull(calculated.get(TRACE_OTEL_EXPORTER));
  }

  private static Map<String, ConfigSetting> latestSettings(
      Map<ConfigOrigin, Map<String, ConfigSetting>> collected) {
    Map<String, ConfigSetting> latest = new HashMap<>();
    for (Map<String, ConfigSetting> settings : collected.values()) {
      for (ConfigSetting setting : settings.values()) {
        ConfigSetting previous = latest.get(setting.key);
        if (previous == null || setting.seqId > previous.seqId) {
          latest.put(setting.key, setting);
        }
      }
    }
    return latest;
  }

  private static Config newConfig() throws ReflectiveOperationException {
    Constructor<Config> constructor = Config.class.getDeclaredConstructor(ConfigProvider.class);
    constructor.setAccessible(true);
    try {
      return constructor.newInstance(ConfigProvider.createDefault());
    } catch (InvocationTargetException e) {
      if (e.getCause() instanceof RuntimeException) {
        throw (RuntimeException) e.getCause();
      }
      throw e;
    }
  }
}
