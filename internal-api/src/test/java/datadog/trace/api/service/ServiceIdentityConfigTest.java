package datadog.trace.api.service;

import static datadog.config.test.ConfigAssertions.assertRuntimeKeyAtBuildTime;
import static datadog.trace.api.service.ServiceIdentityConfig.SERVICE_IDENTITY_CONFIG_DESC;
import static java.util.Collections.emptyMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.test.TestConfigs;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import javax.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class ServiceIdentityConfigTest {
  @Test
  void readsDeclaredDefaults() {
    ServiceIdentityConfig config = TestConfigs.create(SERVICE_IDENTITY_CONFIG_DESC);

    assertNull(config.configuredServiceName());
    assertFalse(config.serviceNameSetByUser());
    assertEquals(emptyMap(), config.tags());
    assertEquals("", config.env());
    assertEquals("", config.version());
    assertNull(config.primaryTag());
  }

  @Test
  void readsConfiguredValues() {
    ServiceIdentityConfig config =
        TestConfigs.create(
            SERVICE_IDENTITY_CONFIG_DESC,
            "DD_SERVICE",
            "my-service",
            "DD_ENV",
            "prod",
            "DD_VERSION",
            "1.2.3",
            "DD_PRIMARY_TAG",
            "primary");

    assertEquals("my-service", config.configuredServiceName());
    assertTrue(config.serviceNameSetByUser());
    assertEquals(tags("env", "prod", "version", "1.2.3"), config.tags());
    assertEquals("prod", config.env());
    assertEquals("1.2.3", config.version());
    assertEquals("primary", config.primaryTag());
  }

  @TableTest({
    "scenario   | service | serviceName | expected",
    "name       | name    |             | name    ",
    "alias      |         | alias       | alias   ",
    "name first | name    | alias       | name    ",
    "empty name | ''      |             | ''      ",
    "neither    |         |             |         "
  })
  void readsServiceNameAlias(
      @Nullable String service, @Nullable String serviceName, @Nullable String expected) {
    ServiceIdentityConfig config =
        TestConfigs.create(
            SERVICE_IDENTITY_CONFIG_DESC, "DD_SERVICE", service, "DD_SERVICE_NAME", serviceName);

    assertEquals(expected, config.configuredServiceName());
  }

  @TableTest({
    "scenario                 | service | setByUser | expected",
    "configured               | name    |           | true    ",
    "passed down by a parent  | name    | false     | false   ",
    "configured explicitly    | name    | true      | true    ",
    "not configured           |         | true      | false   ",
    "not configured with flag |         | false     | false   "
  })
  void tellsWhetherTheUserSetTheServiceName(
      @Nullable String service, @Nullable String setByUser, boolean expected) {
    ServiceIdentityConfig config =
        TestConfigs.create(
            SERVICE_IDENTITY_CONFIG_DESC,
            "DD_SERVICE",
            service,
            "DD_SERVICE_NAME_SET_BY_USER",
            setByUser);

    assertEquals(expected, config.serviceNameSetByUser());
  }

  @TableTest({
    "scenario                       | globalTags        | traceTags | tags          | service | expected            ",
    "legacy global tags             | a:global          |           |               |         | '{a=global}'        ",
    "tags over legacy global tags   | a:global,b:global |           | a:tags        |         | '{a=tags, b=global}'",
    "trace tags over tags           |                   | a:trace   | a:tags,b:tags |         | '{a=trace}'         ",
    "space separated tags           |                   |           | a:1 b:2       |         | '{a=1, b=2}'        ",
    "service tag kept               |                   |           | service:tag   |         | '{service=tag}'     ",
    "service tag dropped            | service:global    |           | service:tag   | name    | '{}'                ",
    "other tags kept with a service |                   |           | a:1,service:x | name    | '{a=1}'             ",
    "invalid tags                   |                   |           | :             |         | '{}'                "
  })
  void mergesTags(
      @Nullable String globalTags,
      @Nullable String traceTags,
      @Nullable String tags,
      @Nullable String service,
      String expected) {
    ServiceIdentityConfig config =
        TestConfigs.create(
            SERVICE_IDENTITY_CONFIG_DESC,
            "DD_TRACE_GLOBAL_TAGS",
            globalTags,
            "DD_TRACE_TAGS",
            traceTags,
            "DD_TAGS",
            tags,
            "DD_SERVICE",
            service);

    assertEquals(expected, new TreeMap<>(config.tags()).toString());
  }

  @Test
  void keepsTheServiceTagOfANamePassedDownByAParent() {
    ServiceIdentityConfig config =
        TestConfigs.create(
            SERVICE_IDENTITY_CONFIG_DESC,
            "DD_SERVICE",
            "detected-by-parent",
            "DD_SERVICE_NAME_SET_BY_USER",
            "false",
            "DD_TAGS",
            "service:tag");

    assertEquals(tags("service", "tag"), config.tags());
  }

  @TableTest({
    "scenario   | env  | version | tags                | expectedEnv | expectedVersion",
    "from keys  | prod | 1.0     | env:dev,version:0.1 | prod        | 1.0            ",
    "from tags  |      |         | env:dev,version:0.1 | dev         | 0.1            ",
    "empty keys | ''   | ''      | env:dev,version:0.1 | dev         | 0.1            ",
    "none       |      |         | a:b                 | ''          | ''             "
  })
  void readsEnvAndVersionFromKeysThenTags(
      @Nullable String env,
      @Nullable String version,
      String tags,
      String expectedEnv,
      String expectedVersion) {
    ServiceIdentityConfig config =
        TestConfigs.create(
            SERVICE_IDENTITY_CONFIG_DESC, "DD_ENV", env, "DD_VERSION", version, "DD_TAGS", tags);

    assertEquals(expectedEnv, config.env());
    assertEquals(expectedVersion, config.version());
    assertEquals(expectedEnv, config.tags().getOrDefault("env", ""));
    assertEquals(expectedVersion, config.tags().getOrDefault("version", ""));
  }

  @Test
  void givesUnmodifiableTags() {
    ServiceIdentityConfig config =
        TestConfigs.create(SERVICE_IDENTITY_CONFIG_DESC, "DD_TAGS", "a:b");

    assertThrows(UnsupportedOperationException.class, () -> config.tags().put("c", "d"));
  }

  @Test
  void holdsOnlyRuntimeSettings() {
    ServiceIdentityConfig config =
        TestConfigs.builder()
            .set("DD_SERVICE", "my-service")
            .buildTime()
            .build()
            .load(SERVICE_IDENTITY_CONFIG_DESC);

    assertEquals("ServiceIdentityConfig{}", config.toString());
    assertRuntimeKeyAtBuildTime(
        "ServiceIdentityConfig.configuredServiceName()",
        "DD_SERVICE",
        config::configuredServiceName);
    assertRuntimeKeyAtBuildTime(
        "ServiceIdentityConfig.configuredServiceName()",
        "DD_SERVICE",
        config::serviceNameSetByUser);
    assertRuntimeKeyAtBuildTime(
        "ServiceIdentityConfig.primaryTag()", "DD_PRIMARY_TAG", config::primaryTag);
    assertRuntimeKeyAtBuildTime(
        "ServiceIdentityConfig.configuredGlobalTags()", "DD_TRACE_GLOBAL_TAGS", config::tags);
  }

  private static Map<String, String> tags(String... keysAndValues) {
    Map<String, String> tags = new HashMap<>();
    for (int i = 0; i < keysAndValues.length; i += 2) {
      tags.put(keysAndValues[i], keysAndValues[i + 1]);
    }
    return tags;
  }
}
