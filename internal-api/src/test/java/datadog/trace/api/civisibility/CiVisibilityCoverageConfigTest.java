package datadog.trace.api.civisibility;

import static datadog.config.test.ConfigAssertions.assertRuntimeKeyAtBuildTime;
import static datadog.trace.api.civisibility.CiVisibilityCoverageConfig.CI_VISIBILITY_COVERAGE_CONFIG_DESC;
import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.test.RecordingConfigReporter;
import datadog.config.test.TestConfigs;
import javax.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class CiVisibilityCoverageConfigTest {
  @Test
  void readsTheDeclaredDefaults() {
    CiVisibilityCoverageConfig config = TestConfigs.create(CI_VISIBILITY_COVERAGE_CONFIG_DESC);

    assertFalse(config.linesEnabled());
    assertFalse(config.linesDisabled());
    assertTrue(config.enabled());
    assertNull(config.reportDumpDir());
    assertEquals(emptyList(), config.flags());
    assertEquals(emptyList(), config.includes());
    assertEquals(
        asList("datadog.trace.*", "org.apache.commons.*", "org.mockito.*"), config.excludes());
    assertArrayEquals(new String[0], config.includedPackages());
    assertArrayEquals(
        new String[] {"datadog/trace/", "org/apache/commons/", "org/mockito/"},
        config.excludedPackages());
    assertEquals(50, config.rootPackagesLimit());
    assertTrue(config.reportUploadEnabled());
  }

  @Test
  void reportsTheDeclaredDefaults() {
    RecordingConfigReporter reporter = new RecordingConfigReporter();

    TestConfigs.builder().reporter(reporter).build().load(CI_VISIBILITY_COVERAGE_CONFIG_DESC);

    assertEquals(
        asList(
            "DD_CIVISIBILITY_CODE_COVERAGE_LINES_ENABLED 1 DEFAULT null",
            "DD_CIVISIBILITY_CODE_COVERAGE_ENABLED 1 DEFAULT true",
            "DD_CIVISIBILITY_CODE_COVERAGE_REPORT_DUMP_DIR 1 DEFAULT null",
            "DD_CODE_COVERAGE_FLAGS 1 DEFAULT null",
            "DD_CIVISIBILITY_CODE_COVERAGE_INCLUDES 1 DEFAULT :",
            "DD_CIVISIBILITY_CODE_COVERAGE_EXCLUDES 1 DEFAULT datadog.trace.*:org.apache.commons.*:org.mockito.*",
            "DD_CIVISIBILITY_CODE_COVERAGE_ROOT_PACKAGES_LIMIT 1 DEFAULT 50",
            "DD_CIVISIBILITY_CODE_COVERAGE_REPORT_UPLOAD_ENABLED 1 DEFAULT true"),
        reporter.reports());
  }

  @Test
  void readsConfiguredValues() {
    CiVisibilityCoverageConfig config =
        TestConfigs.builder()
            .set("DD_CIVISIBILITY_CODE_COVERAGE_ENABLED", "false")
            .set("DD_CIVISIBILITY_CODE_COVERAGE_REPORT_DUMP_DIR", "/tmp/dump")
            .set("DD_CODE_COVERAGE_FLAGS", "type:unit, ,jvm-21")
            .set("DD_CIVISIBILITY_CODE_COVERAGE_INCLUDES", "com.example.*:org.example")
            .set("DD_CIVISIBILITY_CODE_COVERAGE_EXCLUDES", "com.example.internal.*")
            .set("DD_CIVISIBILITY_CODE_COVERAGE_ROOT_PACKAGES_LIMIT", "7")
            .set("DD_CIVISIBILITY_CODE_COVERAGE_REPORT_UPLOAD_ENABLED", "false")
            .build()
            .load(CI_VISIBILITY_COVERAGE_CONFIG_DESC);

    assertFalse(config.enabled());
    assertEquals("/tmp/dump", config.reportDumpDir());
    assertEquals(asList("type:unit", "jvm-21"), config.flags());
    assertEquals(asList("com.example.*", "org.example"), config.includes());
    assertEquals(asList("com.example.internal.*"), config.excludes());
    assertArrayEquals(new String[] {"com/example/", "org/example"}, config.includedPackages());
    assertArrayEquals(new String[] {"com/example/internal/"}, config.excludedPackages());
    assertEquals(7, config.rootPackagesLimit());
    assertFalse(config.reportUploadEnabled());
  }

  @Test
  void returnsACopyOfThePackagePrefixes() {
    CiVisibilityCoverageConfig config = TestConfigs.create(CI_VISIBILITY_COVERAGE_CONFIG_DESC);

    String[] excluded = config.excludedPackages();
    excluded[0] = "changed";

    assertNotSame(excluded, config.excludedPackages());
    assertEquals("datadog/trace/", config.excludedPackages()[0]);
  }

  @TableTest({
    "scenario | value | enabled | disabled",
    "unset    |       | false   | false   ",
    "enabled  | true  | true    | false   ",
    "disabled | false | false   | true    "
  })
  void tellsWhetherTheLineCoverageIsExplicitlySet(
      @Nullable String value, boolean enabled, boolean disabled) {
    CiVisibilityCoverageConfig config =
        TestConfigs.create(
            CI_VISIBILITY_COVERAGE_CONFIG_DESC,
            "DD_CIVISIBILITY_CODE_COVERAGE_LINES_ENABLED",
            value);

    assertEquals(enabled, config.linesEnabled());
    assertEquals(disabled, config.linesDisabled());
  }

  @Test
  void readsTheLineCoverageFromABuildTimeConfig() {
    CiVisibilityCoverageConfig config =
        TestConfigs.builder()
            .set("DD_CIVISIBILITY_CODE_COVERAGE_LINES_ENABLED", "true")
            .buildTime()
            .build()
            .load(CI_VISIBILITY_COVERAGE_CONFIG_DESC);

    assertTrue(config.linesEnabled());
    assertFalse(config.linesDisabled());
    assertRuntimeKeyAtBuildTime(
        "CiVisibilityCoverageConfig.enabled()",
        "DD_CIVISIBILITY_CODE_COVERAGE_ENABLED",
        config::enabled);
    assertRuntimeKeyAtBuildTime(
        "CiVisibilityCoverageConfig.configuredFlags()", "DD_CODE_COVERAGE_FLAGS", config::flags);
  }
}
