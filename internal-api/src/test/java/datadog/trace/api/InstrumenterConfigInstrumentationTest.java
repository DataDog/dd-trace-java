package datadog.trace.api;

import static datadog.trace.api.config.TraceInstrumentationConfig.LEGACY_CONTEXT_MANAGER_ENABLED;
import static datadog.trace.api.config.TraceInstrumentationConfig.RESOLVER_CACHE_CONFIG;
import static datadog.trace.api.config.TraceInstrumentationConfig.TRACE_CLASSES_EXCLUDE;
import static datadog.trace.api.config.TraceInstrumentationConfig.TRACE_METHODS;
import static datadog.trace.test.junit.utils.config.WithConfigExtension.injectSysConfig;
import static java.util.Arrays.asList;
import static java.util.Collections.singleton;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.bootstrap.config.provider.ConfigProvider;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** Tests that {@link InstrumenterConfig} delegates to the instrumentation config group. */
@ExtendWith(WithConfigExtension.class)
@SuppressWarnings("deprecation")
class InstrumenterConfigInstrumentationTest {
  @Test
  @WithConfig(key = TRACE_CLASSES_EXCLUDE, value = "com.example.*,com.other.Bar")
  @WithConfig(key = TRACE_METHODS, value = "com.example.Foo[bar]")
  @WithConfig(key = RESOLVER_CACHE_CONFIG, value = "LEGACY")
  @WithConfig(key = LEGACY_CONTEXT_MANAGER_ENABLED, value = "false")
  void readsSettingsFromTheGroup() {
    InstrumenterConfig config = InstrumenterConfig.get();

    assertEquals(asList("com.example.*", "com.other.Bar"), config.getExcludedClasses());
    assertEquals(singleton("bar"), config.getTraceMethods().get("com.example.Foo"));
    assertFalse(config.isResolverMemoizingEnabled());
    assertFalse(config.isLegacyContextManagerEnabled());
  }

  @Test
  void readsTogglesFromTheProcessWideConfig() {
    assertTrue(InstrumenterConfig.get().isIntegrationEnabled(singletonList("kafka"), true));

    injectSysConfig("trace.kafka.enabled", "false");

    assertFalse(InstrumenterConfig.get().isIntegrationEnabled(singletonList("kafka"), true));
  }

  @Test
  @WithConfig(key = "trace.scala_promise_completion_priority.enabled", value = "true")
  void derivesScalaPromiseCompletionPriorityFromItsToggle() {
    assertTrue(InstrumenterConfig.get().isScalaPromiseCompletionPriorityEnabled());
  }

  @Test
  void readsOverrideProperties() {
    Properties properties = new Properties();
    properties.setProperty(TRACE_CLASSES_EXCLUDE, "com.example.*");
    properties.setProperty("trace.kafka.enabled", "false");

    InstrumenterConfig config =
        new InstrumenterConfig(
            ConfigProvider.withPropertiesOverride(properties),
            GlobalConfig.withPropertiesOverride(properties));

    assertEquals(singletonList("com.example.*"), config.getExcludedClasses());
    assertFalse(config.isIntegrationEnabled(singletonList("kafka"), true));
    assertTrue(InstrumenterConfig.get().getExcludedClasses().isEmpty());
    assertTrue(InstrumenterConfig.get().isIntegrationEnabled(singletonList("kafka"), true));
  }
}
