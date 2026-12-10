package datadog.trace.api.appsec;

import static datadog.config.test.ConfigAssertions.assertRuntimeKeyAtBuildTime;
import static datadog.trace.api.appsec.ApiSecurityConfig.API_SECURITY_CONFIG_DESC;
import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.test.RecordingConfigReporter;
import datadog.config.test.TestConfigs;
import javax.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class ApiSecurityConfigTest {
  @Test
  void readsTheDeclaredDefaults() {
    ApiSecurityConfig config = TestConfigs.create(API_SECURITY_CONFIG_DESC);

    assertTrue(config.enabled());
    assertEquals(30.0f, config.sampleDelay());
    assertTrue(config.endpointCollectionEnabled());
    assertEquals(300, config.endpointCollectionMessageLimit());
    assertEquals(1, config.maxDownstreamRequestBodyAnalysis());
    assertEquals(0.5, config.downstreamRequestBodyAnalysisSampleRate());
  }

  @Test
  void reportsTheDeclaredDefaults() {
    RecordingConfigReporter reporter = new RecordingConfigReporter();

    TestConfigs.builder().reporter(reporter).build().load(API_SECURITY_CONFIG_DESC);

    assertEquals(
        asList(
            "DD_API_SECURITY_ENABLED 1 DEFAULT true",
            "DD_API_SECURITY_SAMPLE_DELAY 1 DEFAULT 30.0",
            "DD_API_SECURITY_ENDPOINT_COLLECTION_ENABLED 1 DEFAULT true",
            "DD_API_SECURITY_ENDPOINT_COLLECTION_MESSAGE_LIMIT 1 DEFAULT 300",
            "DD_API_SECURITY_MAX_DOWNSTREAM_REQUEST_BODY_ANALYSIS 1 DEFAULT 1",
            "DD_API_SECURITY_DOWNSTREAM_BODY_ANALYSIS_SAMPLE_RATE 1 DEFAULT null",
            "DD_API_SECURITY_DOWNSTREAM_REQUEST_BODY_ANALYSIS_SAMPLE_RATE 1 DEFAULT 0.5"),
        reporter.reports());
  }

  @Test
  void readsConfiguredValues() {
    ApiSecurityConfig config =
        TestConfigs.builder()
            .set("DD_API_SECURITY_ENABLED", "false")
            .set("DD_API_SECURITY_SAMPLE_DELAY", "1.5")
            .set("DD_API_SECURITY_ENDPOINT_COLLECTION_ENABLED", "false")
            .set("DD_API_SECURITY_ENDPOINT_COLLECTION_MESSAGE_LIMIT", "10")
            .set("DD_API_SECURITY_MAX_DOWNSTREAM_REQUEST_BODY_ANALYSIS", "4")
            .set("DD_API_SECURITY_DOWNSTREAM_BODY_ANALYSIS_SAMPLE_RATE", "0.25")
            .build()
            .load(API_SECURITY_CONFIG_DESC);

    assertFalse(config.enabled());
    assertEquals(1.5f, config.sampleDelay());
    assertFalse(config.endpointCollectionEnabled());
    assertEquals(10, config.endpointCollectionMessageLimit());
    assertEquals(4, config.maxDownstreamRequestBodyAnalysis());
    assertEquals(0.25, config.downstreamRequestBodyAnalysisSampleRate());
  }

  @Test
  void readsTheExperimentalSwitch() {
    ApiSecurityConfig config =
        TestConfigs.create(
            API_SECURITY_CONFIG_DESC, "DD_EXPERIMENTAL_API_SECURITY_ENABLED", "false");

    assertFalse(config.enabled());
  }

  @TableTest({
    "scenario           | body | requestBody | request | expected",
    "unset              |      |             |         | 0.5     ",
    "request alias      |      |             | 0.1     | 0.1     ",
    "request body       |      | 0.2         |         | 0.2     ",
    "body wins          | 0.3  | 0.2         | 0.1     | 0.3     ",
    "invalid is skipped | oops | 0.2         |         | 0.2     "
  })
  void readsTheDownstreamSampleRate(
      @Nullable String body,
      @Nullable String requestBody,
      @Nullable String request,
      double expected) {
    ApiSecurityConfig config =
        TestConfigs.builder()
            .set("DD_API_SECURITY_DOWNSTREAM_BODY_ANALYSIS_SAMPLE_RATE", body)
            .set("DD_API_SECURITY_DOWNSTREAM_REQUEST_BODY_ANALYSIS_SAMPLE_RATE", requestBody)
            .set("DD_API_SECURITY_DOWNSTREAM_REQUEST_ANALYSIS_SAMPLE_RATE", request)
            .build()
            .load(API_SECURITY_CONFIG_DESC);

    assertEquals(expected, config.downstreamRequestBodyAnalysisSampleRate());
  }

  @Test
  void readsTheEndpointCollectionFromABuildTimeConfig() {
    ApiSecurityConfig config =
        TestConfigs.builder()
            .set("DD_API_SECURITY_ENDPOINT_COLLECTION_ENABLED", "false")
            .buildTime()
            .build()
            .load(API_SECURITY_CONFIG_DESC);

    assertFalse(config.endpointCollectionEnabled());
    assertRuntimeKeyAtBuildTime(
        "ApiSecurityConfig.enabled()", "DD_API_SECURITY_ENABLED", config::enabled);
  }
}
