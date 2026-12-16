package datadog.trace.api;

import static datadog.trace.api.ConfigSetting.NON_DEFAULT_SEQ_ID;
import static datadog.trace.api.config.GeneralConfig.ENV;
import static datadog.trace.api.config.GeneralConfig.PRIMARY_TAG;
import static datadog.trace.api.config.GeneralConfig.SERVICE_NAME;
import static datadog.trace.api.config.GeneralConfig.TAGS;
import static datadog.trace.api.config.GeneralConfig.VERSION;
import static datadog.trace.api.env.FixedCapturedEnvironment.useFixedEnv;
import static datadog.trace.test.junit.utils.config.WithConfigExtension.injectEnvConfig;
import static datadog.trace.util.ConfigStrings.toCanonicalEnvVar;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.ConfigOrigin;
import datadog.trace.api.env.CapturedEnvironment;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** Tests that {@link Config} delegates to the service identity config group. */
@ExtendWith(WithConfigExtension.class)
@SuppressWarnings("deprecation")
class ConfigServiceIdentityTest {
  private Map<String, String> savedEnvironment;

  @BeforeEach
  void saveEnvironment() {
    this.savedEnvironment = new HashMap<>(CapturedEnvironment.get().getProperties());
  }

  @AfterEach
  void restoreEnvironment() {
    useFixedEnv(this.savedEnvironment);
  }

  @Test
  @WithConfig(key = "SERVICE", value = "my-service", env = true)
  @WithConfig(key = TAGS, value = "service:tag,a:b")
  @WithConfig(key = ENV, value = "prod")
  @WithConfig(key = VERSION, value = "1.0")
  @WithConfig(key = PRIMARY_TAG, value = "primary")
  void readsSettingsFromTheGroup() {
    Config config = Config.get();

    assertEquals("my-service", config.getServiceName());
    assertTrue(config.isServiceNameSetByUser());
    assertEquals(tags("a", "b", "env", "prod", "version", "1.0"), config.getGlobalTags());
    assertEquals("prod", config.getEnv());
    assertEquals("1.0", config.getVersion());
    assertEquals("primary", config.getPrimaryTag());
  }

  @Test
  void readsTheDetectedServiceName() {
    CapturedEnvironment.get().getProperties().put(SERVICE_NAME, "detected-service");

    Config config = Config.get(versionOverride());

    assertEquals("detected-service", config.getServiceName());
    assertFalse(config.isServiceNameSetByUser());
  }

  @Test
  void reportsTheConfiguredServiceName() {
    injectEnvConfig("SERVICE", "my-service");

    ConfigSetting setting =
        ConfigCollector.get().collect().get(ConfigOrigin.ENV).get(toCanonicalEnvVar("DD_SERVICE"));
    assertEquals("my-service", setting.stringValue());
  }

  @Test
  void reportsTheDetectedServiceNameInUse() {
    CapturedEnvironment.get().getProperties().put(SERVICE_NAME, "detected-service");
    ConfigCollector.get().collect();

    Config.get(versionOverride());

    ConfigSetting setting =
        ConfigCollector.get().collect().get(ConfigOrigin.ENV).get(toCanonicalEnvVar("DD_SERVICE"));
    assertEquals("detected-service", setting.stringValue());
    assertEquals(NON_DEFAULT_SEQ_ID, setting.seqId);
  }

  @Test
  void readsTheServiceNameOfPropertiesOverride() {
    Properties properties = new Properties();
    properties.setProperty(SERVICE_NAME, "provided-service");
    properties.setProperty(TAGS, "service:tag");

    Config config = Config.get(properties);

    assertEquals("provided-service", config.getServiceName());
    assertTrue(config.isServiceNameSetByUser());
    assertEquals(new HashMap<>(), config.getGlobalTags());
  }

  @Test
  @WithConfig(key = "TRACE_EXPERIMENTAL_FEATURES_ENABLED", value = "DD_TAGS", env = true)
  @WithConfig(key = "SERVICE", value = "my-service", env = true)
  @WithConfig(key = "TAGS", value = "service:tag,a:b c:d", env = true)
  @WithConfig(key = "ENV", value = "prod", env = true)
  void readsExperimentalTagsFormat() {
    Config config = Config.get();

    assertEquals(tags("a", "b c:d", "env", "prod"), config.getGlobalTags());
    assertEquals("prod", config.getEnv());
  }

  /** Returns properties that make {@link Config#get(Properties)} create a new config. */
  private static Properties versionOverride() {
    Properties properties = new Properties();
    properties.setProperty(VERSION, "1.0");
    return properties;
  }

  private static Map<String, String> tags(String... keysAndValues) {
    Map<String, String> tags = new HashMap<>();
    for (int i = 0; i < keysAndValues.length; i += 2) {
      tags.put(keysAndValues[i], keysAndValues[i + 1]);
    }
    return tags;
  }
}
