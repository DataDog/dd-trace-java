package datadog.trace.api.service;

import static datadog.trace.api.env.FixedCapturedEnvironment.useFixedEnv;
import static datadog.trace.api.service.ServiceIdentityConfig.SERVICE_IDENTITY_CONFIG_DESC;
import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.ConfigReporter;
import datadog.config.test.RecordingConfigReporter;
import datadog.config.test.TestConfigs;
import datadog.trace.api.env.CapturedEnvironment;
import java.util.HashMap;
import java.util.Map;
import javax.annotation.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class ServiceNamingTest {
  private Map<String, String> savedEnvironment;

  @BeforeEach
  void saveEnvironment() {
    this.savedEnvironment = new HashMap<>(CapturedEnvironment.get().getProperties());
  }

  @AfterEach
  void restoreEnvironment() {
    useFixedEnv(this.savedEnvironment);
  }

  @TableTest({
    "scenario         | service    | detected | expected        ",
    "configured       | configured | detected | configured      ",
    "configured empty | ''         | detected | ''              ",
    "detected         |            | detected | detected        ",
    "default          |            |          | unnamed-java-app"
  })
  void picksTheConfiguredThenDetectedThenDefaultName(
      @Nullable String service, @Nullable String detected, String expected) {
    ServiceNaming naming = naming(identity("DD_SERVICE", service), detected, ConfigReporter.NO_OP);

    assertEquals(expected, naming.serviceName());
    assertEquals(detected, naming.detectedServiceName());
  }

  @Test
  void tellsWhetherTheUserSetTheServiceName() {
    assertTrue(
        naming(identity("DD_SERVICE", "configured"), "detected", ConfigReporter.NO_OP)
            .serviceNameSetByUser());
    assertFalse(
        naming(
                identity("DD_SERVICE", "passed-down", "DD_SERVICE_NAME_SET_BY_USER", "false"),
                "detected",
                ConfigReporter.NO_OP)
            .serviceNameSetByUser());
    assertFalse(naming(identity(), "detected", ConfigReporter.NO_OP).serviceNameSetByUser());
  }

  @Test
  void reportsTheDetectedNameInUse() {
    RecordingConfigReporter reporter = new RecordingConfigReporter();

    naming(identity(), "detected", reporter);

    assertEquals(singletonList("DD_SERVICE 2 ENV detected"), reporter.reports());
  }

  @TableTest({
    "scenario   | service    | detected",
    "configured | configured | detected",
    "default    |            |         "
  })
  void reportsNothingElse(@Nullable String service, @Nullable String detected) {
    RecordingConfigReporter reporter = new RecordingConfigReporter();

    naming(identity("DD_SERVICE", service), detected, reporter);

    assertEquals(emptyList(), reporter.reports());
  }

  @Test
  void readsTheDetectedNameFromTheCapturedEnvironment() {
    useFixedEnv(singletonMap("service.name", "captured"));

    ServiceNaming naming =
        new ServiceNaming(identity(), CapturedEnvironment.get(), ConfigReporter.NO_OP);

    assertEquals("captured", naming.serviceName());
    assertEquals("captured", naming.detectedServiceName());
  }

  @Test
  void keepsTheDetectedNameWhenTheUserSetOne() {
    useFixedEnv(singletonMap("service.name", "captured"));

    ServiceNaming naming =
        new ServiceNaming(
            identity("DD_SERVICE", "configured"), CapturedEnvironment.get(), ConfigReporter.NO_OP);

    assertEquals("configured", naming.serviceName());
    assertEquals("captured", naming.detectedServiceName());
  }

  @Test
  void detectsNoNameFromAnEmptyEnvironment() {
    useFixedEnv(new HashMap<>());

    ServiceNaming naming =
        new ServiceNaming(identity(), CapturedEnvironment.get(), ConfigReporter.NO_OP);

    assertEquals("unnamed-java-app", naming.serviceName());
    assertNull(naming.detectedServiceName());
  }

  private static ServiceIdentityConfig identity(String... namesAndValues) {
    return TestConfigs.create(SERVICE_IDENTITY_CONFIG_DESC, namesAndValues);
  }

  private static ServiceNaming naming(
      ServiceIdentityConfig identity, @Nullable String detected, ConfigReporter reporter) {
    return new ServiceNaming(identity, detected, reporter);
  }
}
