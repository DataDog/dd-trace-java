package datadog.trace.api;

import static datadog.trace.api.ConfigDefaults.DEFAULT_AGENT_WRITER_TYPE;
import static datadog.trace.api.config.GeneralConfig.SDK_MODE;
import static datadog.trace.api.config.GeneralConfig.TRACE_OTEL_SEMANTICS_ENABLED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.bootstrap.config.provider.ConfigProvider;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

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
    assertDatadogModeDefaults(newConfig());
  }

  @Test
  @WithConfig(key = SDK_MODE, value = "datadog")
  void datadogModeKeepsDefaults() throws ReflectiveOperationException {
    assertDatadogModeDefaults(newConfig());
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

  private static void assertDatadogModeDefaults(Config config) {
    ConfigCollector.get().collect();

    assertEquals(SdkMode.DATADOG, config.getSdkMode());
    assertFalse(config.isTraceOtelEnabled());
    assertFalse(config.isMetricsOtelEnabled());
    assertFalse(config.isLogsOtelEnabled());
    assertFalse(config.isTraceOtelSemanticsEnabled());
    assertFalse(config.isTraceOtlpExporterEnabled());
    assertFalse(config.isTraceOtelSdkSelfMonitoringMetricsEnabled());
    assertEquals(DEFAULT_AGENT_WRITER_TYPE, config.getWriterType());
    assertNull(
        ConfigCollector.get()
            .collect()
            .getOrDefault(ConfigOrigin.CALCULATED, new HashMap<>())
            .get("writer.type"));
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
