package datadog.trace.api;

import static datadog.trace.api.config.GeneralConfig.TELEMETRY_ENABLED;
import static datadog.trace.api.config.IastConfig.IAST_DB_ROWS_TO_TAINT;
import static datadog.trace.api.config.IastConfig.IAST_DETECTION_MODE;
import static datadog.trace.api.config.IastConfig.IAST_ENABLED;
import static datadog.trace.api.config.IastConfig.IAST_MAX_CONCURRENT_REQUESTS;
import static datadog.trace.api.config.IastConfig.IAST_REDACTION_ENABLED;
import static datadog.trace.api.config.IastConfig.IAST_STACKTRACE_LEAK_SUPPRESS_DEPRECATED;
import static datadog.trace.api.config.IastConfig.IAST_TELEMETRY_VERBOSITY;
import static datadog.trace.api.config.IastConfig.IAST_WEAK_HASH_ALGORITHMS;
import static datadog.trace.api.iast.IastDetectionMode.UNLIMITED;
import static java.util.Collections.singleton;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.api.iast.IastDetectionMode;
import datadog.trace.api.iast.telemetry.Verbosity;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** Tests that {@link Config} and {@link InstrumenterConfig} read the IAST group. */
@ExtendWith(WithConfigExtension.class)
class ConfigIastTest {
  @Test
  @SuppressWarnings("deprecation")
  @WithConfig(key = IAST_ENABLED, value = "true")
  @WithConfig(key = IAST_DETECTION_MODE, value = "FULL")
  @WithConfig(key = IAST_REDACTION_ENABLED, value = "false")
  @WithConfig(key = IAST_WEAK_HASH_ALGORITHMS, value = "MD5")
  @WithConfig(key = IAST_STACKTRACE_LEAK_SUPPRESS_DEPRECATED, value = "true")
  @WithConfig(key = IAST_DB_ROWS_TO_TAINT, value = "3")
  @WithConfig(key = IAST_TELEMETRY_VERBOSITY, value = "DEBUG")
  void readsSettingsFromTheGroup() {
    Config config = Config.get();

    assertEquals(ProductActivation.FULLY_ENABLED, InstrumenterConfig.get().getIastActivation());
    assertFalse(InstrumenterConfig.get().isIastFullyDisabled());
    assertEquals(ProductActivation.FULLY_ENABLED, config.getIastActivation());
    assertEquals(IastDetectionMode.FULL, config.getIastDetectionMode());
    assertEquals(UNLIMITED, config.getIastMaxConcurrentRequests());
    assertFalse(config.isIastRedactionEnabled());
    assertEquals(singleton("MD5"), config.getIastWeakHashAlgorithms());
    assertTrue(config.isIastStacktraceLeakSuppress());
    assertEquals(3, config.getIastDbRowsToTaint());
    assertEquals(Verbosity.DEBUG, config.getIastTelemetryVerbosity());
  }

  @Test
  @WithConfig(key = IAST_ENABLED, value = "false")
  void tellsWhetherIastIsExplicitlyDisabled() {
    assertEquals(ProductActivation.FULLY_DISABLED, InstrumenterConfig.get().getIastActivation());
    assertTrue(InstrumenterConfig.get().isIastFullyDisabled());
  }

  @Test
  void readsTheDefaults() {
    assertEquals(ProductActivation.FULLY_DISABLED, InstrumenterConfig.get().getIastActivation());
    assertFalse(InstrumenterConfig.get().isIastFullyDisabled());
    assertEquals(4, Config.get().getIastConfig().maxConcurrentRequests());
  }

  @Test
  @WithConfig(key = IAST_TELEMETRY_VERBOSITY, value = "DEBUG")
  @WithConfig(key = TELEMETRY_ENABLED, value = "false")
  void turnsTheTelemetryVerbosityOffWithoutTelemetry() {
    Config config = Config.get();

    assertEquals(Verbosity.DEBUG, config.getIastConfig().telemetryVerbosity());
    assertEquals(Verbosity.OFF, config.getIastTelemetryVerbosity());
  }

  @Test
  void readsTheGroupFromOverrideProperties() {
    Properties properties = new Properties();
    properties.setProperty(IAST_MAX_CONCURRENT_REQUESTS, "9");
    properties.setProperty(IAST_REDACTION_ENABLED, "false");

    Config config = Config.get(properties);

    assertEquals(9, config.getIastConfig().maxConcurrentRequests());
    assertFalse(config.getIastConfig().redactionEnabled());
    assertEquals(4, Config.get().getIastConfig().maxConcurrentRequests());
  }
}
