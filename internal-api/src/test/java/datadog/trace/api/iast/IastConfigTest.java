package datadog.trace.api.iast;

import static datadog.config.test.ConfigAssertions.assertRuntimeKeyAtBuildTime;
import static datadog.trace.api.ConfigDefaults.DEFAULT_IAST_REDACTION_NAME_PATTERN;
import static datadog.trace.api.ConfigDefaults.DEFAULT_IAST_REDACTION_VALUE_PATTERN;
import static datadog.trace.api.iast.IastConfig.IAST_CONFIG_DESC;
import static datadog.trace.api.iast.IastDetectionMode.UNLIMITED;
import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.test.RecordingConfigReporter;
import datadog.config.test.TestConfigs;
import datadog.trace.api.ProductActivation;
import datadog.trace.api.iast.telemetry.Verbosity;
import java.util.HashSet;
import java.util.Set;
import javax.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class IastConfigTest {
  private static final Set<String> DEFAULT_WEAK_HASH_ALGORITHMS =
      new HashSet<>(asList("SHA1", "SHA-1", "MD2", "MD5", "RIPEMD128", "MD4"));

  @Test
  void readsTheDeclaredDefaults() {
    IastConfig config = TestConfigs.create(IAST_CONFIG_DESC);

    assertEquals(ProductActivation.FULLY_DISABLED, config.activation());
    assertEquals(IastDetectionMode.DEFAULT, config.detectionMode());
    assertFalse(config.experimentalPropagationEnabled());
    assertTrue(config.anonymousClassesEnabled());
    assertFalse(config.debugEnabled());
    assertEquals(IastContext.Mode.REQUEST, config.contextMode());
    assertEquals(4, config.maxConcurrentRequests());
    assertEquals(2, config.vulnerabilitiesPerRequest());
    assertEquals(33f, config.requestSampling());
    assertTrue(config.deduplicationEnabled());
    assertEquals(10, config.maxRangeCount());
    assertEquals(DEFAULT_WEAK_HASH_ALGORITHMS, config.weakHashAlgorithms());
    assertTrue(config.weakCipherAlgorithms().matcher("DESEDE").matches());
    assertFalse(config.weakCipherAlgorithms().matcher("AES").matches());
    assertEquals(Verbosity.INFORMATION, config.telemetryVerbosity());
    assertTrue(config.redactionEnabled());
    assertEquals(DEFAULT_IAST_REDACTION_NAME_PATTERN, config.redactionNamePattern());
    assertEquals(DEFAULT_IAST_REDACTION_VALUE_PATTERN, config.redactionValuePattern());
    assertEquals(250, config.truncationMaxValueLength());
    assertFalse(config.stackTraceLeakSuppress());
    assertTrue(config.hardcodedSecretEnabled());
    assertFalse(config.sourceMappingEnabled());
    assertEquals(1000, config.sourceMappingMaxSize());
    assertTrue(config.stackTraceEnabled());
    assertNull(config.securityControlsConfiguration());
    assertEquals(1, config.dbRowsToTaint());
  }

  @Test
  void reportsTheDeclaredDefaults() {
    RecordingConfigReporter reporter = new RecordingConfigReporter();

    TestConfigs.builder().reporter(reporter).build().load(IAST_CONFIG_DESC);

    assertEquals(
        asList(
            "DD_IAST_ENABLED 1 DEFAULT false",
            "DD_IAST_DETECTION_MODE 1 DEFAULT DEFAULT",
            "DD_IAST_EXPERIMENTAL_PROPAGATION_ENABLED 1 DEFAULT false",
            "DD_IAST_ANONYMOUS_CLASSES_ENABLED 1 DEFAULT true",
            "DD_IAST_DEBUG_ENABLED 1 DEFAULT false",
            "DD_IAST_CONTEXT_MODE 1 DEFAULT REQUEST",
            "DD_IAST_MAX_CONCURRENT_REQUESTS 1 DEFAULT 4",
            "DD_IAST_VULNERABILITIES_PER_REQUEST 1 DEFAULT 2",
            "DD_IAST_REQUEST_SAMPLING 1 DEFAULT 33.0",
            "DD_IAST_DEDUPLICATION_ENABLED 1 DEFAULT true",
            "DD_IAST_MAX_RANGE_COUNT 1 DEFAULT 10",
            "DD_IAST_WEAK_HASH_ALGORITHMS 1 DEFAULT "
                + String.join(",", DEFAULT_WEAK_HASH_ALGORITHMS),
            "DD_IAST_WEAK_CIPHER_ALGORITHMS 1 DEFAULT null",
            "DD_IAST_TELEMETRY_VERBOSITY 1 DEFAULT INFORMATION",
            "DD_IAST_REDACTION_ENABLED 1 DEFAULT true",
            "DD_IAST_REDACTION_NAME_PATTERN 1 DEFAULT " + DEFAULT_IAST_REDACTION_NAME_PATTERN,
            "DD_IAST_REDACTION_VALUE_PATTERN 1 DEFAULT " + DEFAULT_IAST_REDACTION_VALUE_PATTERN,
            "DD_IAST_TRUNCATION_MAX_VALUE_LENGTH 1 DEFAULT 250",
            "DD_IAST_STACK_TRACE_LEAK_SUPPRESS 1 DEFAULT false",
            "DD_IAST_HARDCODED_SECRET_ENABLED 1 DEFAULT true",
            "DD_IAST_SOURCE_MAPPING_ENABLED 1 DEFAULT false",
            "DD_IAST_SOURCE_MAPPING_MAX_SIZE 1 DEFAULT 1000",
            "DD_IAST_STACK_TRACE_ENABLED 1 DEFAULT true",
            "DD_IAST_SECURITY_CONTROLS_CONFIGURATION 1 DEFAULT null",
            "DD_IAST_DB_ROWS_TO_TAINT 1 DEFAULT 1"),
        reporter.reports());
  }

  @Test
  void readsConfiguredValues() {
    IastConfig config =
        TestConfigs.builder()
            .set("DD_IAST_ENABLED", "true")
            .set("DD_IAST_EXPERIMENTAL_PROPAGATION_ENABLED", "true")
            .set("DD_IAST_ANONYMOUS_CLASSES_ENABLED", "false")
            .set("DD_IAST_DEBUG_ENABLED", "true")
            .set("DD_IAST_CONTEXT_MODE", "global")
            .set("DD_IAST_MAX_CONCURRENT_REQUESTS", "8")
            .set("DD_IAST_VULNERABILITIES_PER_REQUEST", "5")
            .set("DD_IAST_REQUEST_SAMPLING", "50.5")
            .set("DD_IAST_DEDUPLICATION_ENABLED", "false")
            .set("DD_IAST_MAX_RANGE_COUNT", "3")
            .set("DD_IAST_WEAK_HASH_ALGORITHMS", "MD5, SHA1")
            .set("DD_IAST_WEAK_CIPHER_ALGORITHMS", "^AES.*$")
            .set("DD_IAST_TELEMETRY_VERBOSITY", "DEBUG")
            .set("DD_IAST_REDACTION_ENABLED", "false")
            .set("DD_IAST_REDACTION_NAME_PATTERN", "name")
            .set("DD_IAST_REDACTION_VALUE_PATTERN", "value")
            .set("DD_IAST_TRUNCATION_MAX_VALUE_LENGTH", "100")
            .set("DD_IAST_STACK_TRACE_LEAK_SUPPRESS", "true")
            .set("DD_IAST_HARDCODED_SECRET_ENABLED", "false")
            .set("DD_IAST_SOURCE_MAPPING_ENABLED", "true")
            .set("DD_IAST_SOURCE_MAPPING_MAX_SIZE", "10")
            .set("DD_IAST_STACK_TRACE_ENABLED", "false")
            .set("DD_IAST_SECURITY_CONTROLS_CONFIGURATION", "SANITIZER:XSS:a.B:c")
            .set("DD_IAST_DB_ROWS_TO_TAINT", "7")
            .build()
            .load(IAST_CONFIG_DESC);

    assertEquals(ProductActivation.FULLY_ENABLED, config.activation());
    assertTrue(config.experimentalPropagationEnabled());
    assertFalse(config.anonymousClassesEnabled());
    assertTrue(config.debugEnabled());
    assertEquals(IastContext.Mode.GLOBAL, config.contextMode());
    assertEquals(8, config.maxConcurrentRequests());
    assertEquals(5, config.vulnerabilitiesPerRequest());
    assertEquals(50.5f, config.requestSampling());
    assertFalse(config.deduplicationEnabled());
    assertEquals(3, config.maxRangeCount());
    assertEquals(new HashSet<>(asList("MD5", "SHA1")), config.weakHashAlgorithms());
    assertTrue(config.weakCipherAlgorithms().matcher("AES").matches());
    assertFalse(config.weakCipherAlgorithms().matcher("DESEDE").matches());
    assertEquals(Verbosity.DEBUG, config.telemetryVerbosity());
    assertFalse(config.redactionEnabled());
    assertEquals("name", config.redactionNamePattern());
    assertEquals("value", config.redactionValuePattern());
    assertEquals(100, config.truncationMaxValueLength());
    assertTrue(config.stackTraceLeakSuppress());
    assertFalse(config.hardcodedSecretEnabled());
    assertTrue(config.sourceMappingEnabled());
    assertEquals(10, config.sourceMappingMaxSize());
    assertFalse(config.stackTraceEnabled());
    assertEquals("SANITIZER:XSS:a.B:c", config.securityControlsConfiguration());
    assertEquals(7, config.dbRowsToTaint());
  }

  @TableTest({
    "scenario       | enabled  | expected        ",
    "unset          |          | FULLY_DISABLED  ",
    "blank is unset | ' '      | FULLY_DISABLED  ",
    "inactive       | inactive | ENABLED_INACTIVE",
    "true           | TRUE     | FULLY_ENABLED   ",
    "one            | 1        | FULLY_ENABLED   ",
    "false          | false    | FULLY_DISABLED  ",
    "anything else  | auto     | FULLY_DISABLED  "
  })
  void readsTheActivation(@Nullable String enabled, ProductActivation expected) {
    IastConfig config = TestConfigs.create(IAST_CONFIG_DESC, "DD_IAST_ENABLED", enabled);

    assertEquals(expected, config.activation());
  }

  @Test
  void liftsTheDetectionLimitsInFullDetection() {
    IastConfig config =
        TestConfigs.builder()
            .set("DD_IAST_DETECTION_MODE", "FULL")
            .set("DD_IAST_MAX_CONCURRENT_REQUESTS", "8")
            .set("DD_IAST_VULNERABILITIES_PER_REQUEST", "5")
            .set("DD_IAST_REQUEST_SAMPLING", "50")
            .set("DD_IAST_DEDUPLICATION_ENABLED", "true")
            .set("DD_IAST_MAX_RANGE_COUNT", "3")
            .build()
            .load(IAST_CONFIG_DESC);

    assertEquals(IastDetectionMode.FULL, config.detectionMode());
    assertEquals(UNLIMITED, config.maxConcurrentRequests());
    assertEquals(UNLIMITED, config.vulnerabilitiesPerRequest());
    assertEquals(100f, config.requestSampling());
    assertFalse(config.deduplicationEnabled());
    assertEquals(Integer.MAX_VALUE, config.maxRangeCount());
  }

  @Test
  void readsTheDeprecatedStackTraceKeys() {
    IastConfig config =
        TestConfigs.builder()
            .set("DD_IAST_STACKTRACE_ENABLED", "false")
            .set("DD_IAST_STACKTRACE_LEAK_SUPPRESS", "true")
            .build()
            .load(IAST_CONFIG_DESC);

    assertFalse(config.stackTraceEnabled());
    assertTrue(config.stackTraceLeakSuppress());
  }

  @TableTest({
    "scenario      | algorithms | expected",
    "invalid regex | '['        | true    ",
    "empty regex   | ''         | false   "
  })
  void readsTheWeakCipherAlgorithms(String algorithms, boolean desedeIsWeak) {
    IastConfig config =
        TestConfigs.create(IAST_CONFIG_DESC, "DD_IAST_WEAK_CIPHER_ALGORITHMS", algorithms);

    assertEquals(desedeIsWeak, config.weakCipherAlgorithms().matcher("DESEDE").matches());
  }

  @Test
  void readsAnEmptyWeakHashAlgorithmListAsNone() {
    IastConfig config = TestConfigs.create(IAST_CONFIG_DESC, "DD_IAST_WEAK_HASH_ALGORITHMS", "");

    assertTrue(config.weakHashAlgorithms().isEmpty());
  }

  @Test
  void readsTheBuildTimeSwitchesFromABuildTimeConfig() {
    IastConfig config =
        TestConfigs.builder()
            .set("DD_IAST_ENABLED", "true")
            .set("DD_IAST_DETECTION_MODE", "FULL")
            .set("DD_IAST_EXPERIMENTAL_PROPAGATION_ENABLED", "true")
            .set("DD_IAST_ANONYMOUS_CLASSES_ENABLED", "false")
            .buildTime()
            .build()
            .load(IAST_CONFIG_DESC);

    assertEquals(ProductActivation.FULLY_ENABLED, config.activation());
    assertEquals(IastDetectionMode.FULL, config.detectionMode());
    assertTrue(config.experimentalPropagationEnabled());
    assertFalse(config.anonymousClassesEnabled());
    assertRuntimeKeyAtBuildTime(
        "IastConfig.debugEnabled()", "DD_IAST_DEBUG_ENABLED", config::debugEnabled);
    assertRuntimeKeyAtBuildTime(
        "IastConfig.configuredWeakHashAlgorithms()",
        "DD_IAST_WEAK_HASH_ALGORITHMS",
        config::weakHashAlgorithms);
  }
}
