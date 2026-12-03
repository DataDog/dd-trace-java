package datadog.trace.api;

import static datadog.config.ConfigOrigin.JVM_PROP;
import static datadog.config.Lifecycle.BUILD_TIME;
import static datadog.config.internal.ConfigInternals.isBuildTime;
import static datadog.config.internal.ConfigInternals.resolve;
import static datadog.trace.test.junit.utils.config.WithConfigExtension.injectEnvConfig;
import static datadog.trace.test.junit.utils.config.WithConfigExtension.injectSysConfig;
import static datadog.trace.test.util.ThreadUtils.runConcurrently;
import static java.util.Collections.emptyList;
import static java.util.Collections.newSetFromMap;
import static java.util.Collections.synchronizedSet;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.Config;
import datadog.config.Lifecycle;
import datadog.config.internal.Conversion;
import datadog.config.internal.FamilySpec;
import datadog.config.internal.GroupDescriptor;
import datadog.config.internal.KeySpec;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.lang.reflect.Field;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(WithConfigExtension.class)
class GlobalConfigTest {
  private static final KeySpec<String> SERVICE =
      KeySpec.builder("DD_SERVICE", Conversion.STRING).build();
  private static final KeySpec<String> VERSION =
      KeySpec.builder("DD_VERSION", Conversion.STRING).build();
  private static final KeySpec<Boolean> KAFKA =
      KeySpec.builder("DD_TRACE_KAFKA_ENABLED", Conversion.BOOLEAN)
          .defaultValue(true)
          .lifecycle(BUILD_TIME)
          .build();

  @AfterEach
  void forgetFrozenBuildTimeValues() {
    GlobalConfig.FrozenBuildTimeValues.values = null;
  }

  @Test
  @WithConfig(key = "service", value = "lazy-service")
  void buildsRuntimeConfigFromDefaultSourcesWhenFirstReadBeforeAnyInstall() throws Exception {
    uninstall();
    ConfigCollector.get().collect();

    Config config = GlobalConfig.current();

    assertSame(config, GlobalConfig.current());
    assertFalse(isBuildTime(config));
    assertEquals("lazy-service", resolve(config, SERVICE));
    Map<String, ConfigSetting> reported = ConfigCollector.get().collect().get(JVM_PROP);
    assertNotNull(reported);
    assertEquals("lazy-service", reported.get("DD_SERVICE").value);
  }

  @Test
  void buildsDefaultConfigOnceWhenReadConcurrently() throws Throwable {
    uninstall();
    Set<Config> configs = synchronizedSet(newSetFromMap(new IdentityHashMap<>()));

    runConcurrently(8, 8, () -> configs.add(GlobalConfig.current()));

    assertEquals(1, configs.size());
    assertSame(GlobalConfig.current(), configs.iterator().next());
  }

  @Test
  void installReplacesConfig() {
    Config config = Config.builder().build();

    GlobalConfig.install(config);

    assertSame(config, GlobalConfig.current());
    assertThrows(NullPointerException.class, () -> GlobalConfig.install(null));
    assertSame(config, GlobalConfig.current());
  }

  @Test
  void loadsGroupsFromProcessWideConfig() {
    Config config = Config.builder().build();
    GlobalConfig.install(config);
    GroupDescriptor<Object> descriptor = new ObjectGroupDescriptor();

    Object group = GlobalConfig.load(descriptor);

    assertSame(group, config.load(descriptor));
    assertSame(group, GlobalConfig.load(descriptor));
  }

  @Test
  @WithConfig(key = "service", value = "annotated-service")
  void testHelpersInstallNewSnapshotOfDefaultSources() {
    Config annotated = GlobalConfig.current();
    assertEquals("annotated-service", resolve(annotated, SERVICE));

    injectSysConfig("service", "injected-service");

    Config injected = GlobalConfig.current();
    assertNotSame(annotated, injected);
    assertEquals("injected-service", resolve(injected, SERVICE));
    assertEquals("injected-service", datadog.trace.api.Config.get().getServiceName());
    assertEquals("annotated-service", resolve(annotated, SERVICE));

    injectEnvConfig("TRACE_KAFKA_ENABLED", "false");

    assertFalse(resolve(GlobalConfig.current(), KAFKA));
  }

  @Test
  void installsRuntimeConfigInJvm() {
    GlobalConfig.installDefault();

    assertFalse(isBuildTime(GlobalConfig.current()));
  }

  @Test
  @WithConfig(key = "service", value = "safe-service")
  void installsDefaultConfigWithoutThrowing() {
    GlobalConfig.install(Config.builder().build());

    GlobalConfig.tryInstallDefault();

    assertEquals("safe-service", resolve(GlobalConfig.current(), SERVICE));
  }

  @Test
  void imageRuntimeKeepsBuildTimeValuesResolvedDuringImageBuild() {
    injectSysConfig("trace.kafka.enabled", "false");
    injectSysConfig("service", "build-service");
    Config build = GlobalConfig.createDefault(true, false);
    assertTrue(isBuildTime(build));
    assertNotNull(GlobalConfig.FrozenBuildTimeValues.values);
    resolve(build, KAFKA);

    injectSysConfig("trace.kafka.enabled", "true");
    injectSysConfig("service", "runtime-service");
    Config image = GlobalConfig.createDefault(false, true);

    assertFalse(isBuildTime(image));
    assertFalse(resolve(image, KAFKA));
    assertEquals("runtime-service", resolve(image, SERVICE));
  }

  @Test
  void imageRuntimeWithoutBuildTimeValuesReadsLiveSources() {
    injectSysConfig("trace.kafka.enabled", "false");

    Config image = GlobalConfig.createDefault(false, true);

    assertFalse(resolve(image, KAFKA));
  }

  @Test
  @WithConfig(key = "version", value = "sys-version")
  void buildsOverrideConfigWithoutInstallingIt() {
    Config installed = Config.builder().build();
    GlobalConfig.install(installed);
    Properties properties = new Properties();
    properties.setProperty("service", "provided-service");
    properties.setProperty("version", "provided-version");
    ConfigCollector.get().collect();

    Config config = GlobalConfig.withPropertiesOverride(properties);

    assertFalse(isBuildTime(config));
    assertEquals("provided-service", resolve(config, SERVICE));
    assertEquals("sys-version", resolve(config, VERSION));
    Map<String, ConfigSetting> reported = ConfigCollector.get().collect().get(JVM_PROP);
    assertNotNull(reported);
    assertEquals("provided-service", reported.get("DD_SERVICE").value);
    assertSame(installed, GlobalConfig.current());
  }

  private static void uninstall() throws ReflectiveOperationException {
    Field config = GlobalConfig.class.getDeclaredField("config");
    config.setAccessible(true);
    config.set(null, null);
  }

  /** A descriptor of a group without keys, which creates a new object. */
  private static final class ObjectGroupDescriptor implements GroupDescriptor<Object> {
    @Override
    public Object create(Config config) {
      return new Object();
    }

    @Override
    public Class<Object> groupType() {
      return Object.class;
    }

    @Override
    public Lifecycle lifecycle() {
      return Lifecycle.RUNTIME;
    }

    @Override
    public List<KeySpec<?>> keys() {
      return emptyList();
    }

    @Override
    public List<FamilySpec<?>> families() {
      return emptyList();
    }

    @Override
    public void readDerivedValues(Object group) {}
  }
}
