package datadog.trace.api;

import static datadog.trace.api.config.AppSecConfig.API_SECURITY_ENABLED;
import static datadog.trace.api.config.AppSecConfig.API_SECURITY_ENDPOINT_COLLECTION_ENABLED;
import static datadog.trace.api.config.AppSecConfig.API_SECURITY_SAMPLE_DELAY;
import static datadog.trace.api.config.AppSecConfig.APPSEC_AUTO_USER_INSTRUMENTATION_MODE;
import static datadog.trace.api.config.AppSecConfig.APPSEC_ENABLED;
import static datadog.trace.api.config.AppSecConfig.APPSEC_IP_ADDR_HEADER;
import static datadog.trace.api.config.AppSecConfig.APPSEC_MAX_FILE_CONTENT_COUNT;
import static datadog.trace.api.config.AppSecConfig.APPSEC_RASP_ENABLED;
import static datadog.trace.api.config.AppSecConfig.APPSEC_RULES_FILE;
import static datadog.trace.api.config.AppSecConfig.APPSEC_SCA_ENABLED;
import static datadog.trace.api.config.AppSecConfig.APPSEC_SCA_MAX_TRACKED_DEPENDENCIES;
import static datadog.trace.api.config.AppSecConfig.APPSEC_WAF_TIMEOUT;
import static datadog.trace.api.config.TracerConfig.TRACE_CLIENT_IP_HEADER;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** Tests that {@link Config} and {@link InstrumenterConfig} read the AppSec groups. */
@ExtendWith(WithConfigExtension.class)
class ConfigAppSecTest {
  @Test
  @SuppressWarnings("deprecation")
  @WithConfig(key = APPSEC_ENABLED, value = "true")
  @WithConfig(key = APPSEC_RASP_ENABLED, value = "false")
  @WithConfig(key = APPSEC_RULES_FILE, value = "/rules.json")
  @WithConfig(key = APPSEC_WAF_TIMEOUT, value = "42")
  @WithConfig(key = APPSEC_MAX_FILE_CONTENT_COUNT, value = "3")
  @WithConfig(key = API_SECURITY_ENABLED, value = "false")
  @WithConfig(key = API_SECURITY_SAMPLE_DELAY, value = "2.5")
  @WithConfig(key = API_SECURITY_ENDPOINT_COLLECTION_ENABLED, value = "false")
  @WithConfig(key = APPSEC_SCA_ENABLED, value = "true")
  @WithConfig(key = APPSEC_SCA_MAX_TRACKED_DEPENDENCIES, value = "7")
  void readsSettingsFromTheGroups() {
    Config config = Config.get();

    assertEquals(ProductActivation.FULLY_ENABLED, InstrumenterConfig.get().getAppSecActivation());
    assertEquals(ProductActivation.FULLY_ENABLED, config.getAppSecActivation());
    assertFalse(InstrumenterConfig.get().isAppSecRaspEnabled());
    assertFalse(config.isAppSecRaspEnabled());
    assertFalse(InstrumenterConfig.get().isApiSecurityEndpointCollectionEnabled());
    assertEquals("/rules.json", config.getAppSecRulesFile());
    assertEquals(42, config.getAppSecWafTimeout());
    assertEquals(3, config.getAppSecMaxFileContentCount());
    assertFalse(config.isApiSecurityEnabled());
    assertEquals(2.5f, config.getApiSecuritySampleDelay());
    assertTrue(config.isAppSecScaEnabled());
    assertEquals(7, config.getAppSecScaMaxTrackedDependencies());
  }

  @Test
  @SuppressWarnings("deprecation")
  void readsTheDefaults() {
    Config config = Config.get();

    assertEquals(ProductActivation.ENABLED_INACTIVE, config.getAppSecActivation());
    assertTrue(config.isAppSecRaspEnabled());
    assertNull(config.getAppSecRulesFile());
    assertNull(config.getAppSecHttpBlockedTemplateHtml());
    assertNull(config.getAppSecHttpBlockedTemplateJson());
    assertEquals(UserIdCollectionMode.IDENTIFICATION, config.getAppSecUserIdCollectionMode());
    assertTrue(config.isApiSecurityEnabled());
    assertEquals(0.5, config.getApiSecurityDownstreamRequestBodyAnalysisSampleRate());
    assertFalse(config.isAppSecScaEnabled());
  }

  @Test
  void readsTheGroupsFromOverrideProperties() {
    Properties properties = new Properties();
    properties.setProperty(APPSEC_WAF_TIMEOUT, "7");
    properties.setProperty(API_SECURITY_ENABLED, "false");
    properties.setProperty(APPSEC_SCA_ENABLED, "true");

    Config config = Config.get(properties);

    assertEquals(7, config.getAppSecConfig().wafTimeout());
    assertFalse(config.getApiSecurityConfig().enabled());
    assertTrue(config.getScaConfig().enabled());
    assertEquals(100000, Config.get().getAppSecConfig().wafTimeout());
  }

  @Test
  @WithConfig(key = APPSEC_AUTO_USER_INSTRUMENTATION_MODE, value = "anon")
  void makesTheConfiguredUserIdCollectionModeCurrent() {
    Config.get();

    assertEquals(UserIdCollectionMode.ANONYMIZATION, UserIdCollectionMode.get());
  }

  @Test
  @WithConfig(key = APPSEC_IP_ADDR_HEADER, value = "X-AppSec-Ip")
  void fallsBackToTheAppSecClientIpHeader() {
    assertEquals("x-appsec-ip", Config.get().getTraceClientIpHeader());
  }

  @Test
  @WithConfig(key = APPSEC_IP_ADDR_HEADER, value = "X-AppSec-Ip")
  @WithConfig(key = TRACE_CLIENT_IP_HEADER, value = "X-Trace-Ip")
  void prefersTheTraceClientIpHeader() {
    assertEquals("x-trace-ip", Config.get().getTraceClientIpHeader());
  }
}
