package datadog.config.sample;

import static datadog.config.ConfigOrigin.ENV;
import static datadog.config.ConfigOrigin.JVM_PROP;
import static datadog.config.Lifecycle.BUILD_TIME;
import static datadog.config.Lifecycle.RUNTIME;
import static datadog.config.internal.ConfigInternals.freeze;
import static datadog.config.sample.AIGuardConfig.AI_GUARD_CONFIG_DESC;
import static datadog.config.test.ConfigAssertions.assertRuntimeKeyAtBuildTime;
import static java.util.Arrays.asList;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.Config;
import datadog.config.FrozenConfig;
import datadog.config.RecordingDiagnostics;
import datadog.config.internal.KeySpec;
import datadog.config.source.MapConfigSource;
import datadog.config.test.RecordingConfigReporter;
import datadog.config.test.TestConfigs;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class AIGuardConfigTest {
  private final RecordingConfigReporter reporter = new RecordingConfigReporter();
  private final RecordingDiagnostics diagnostics = new RecordingDiagnostics();

  @Test
  void readsDeclaredDefaults() {
    AIGuardConfig config = TestConfigs.create(AI_GUARD_CONFIG_DESC);

    assertInstanceOf(AIGuardConfigImpl.class, config);
    assertFalse(config.enabled());
    assertEquals(10000, config.timeout());
    assertEquals("https://app.datadoghq.com/api/v2/ai-guard", config.endpoint());
    assertFalse(config.openAiEnabled());
  }

  @Test
  void readsConfiguredValues() {
    AIGuardConfig config =
        TestConfigs.builder()
            .set("DD_AI_GUARD_ENABLED", "true")
            .set("DD_AI_GUARD_TIMEOUT", "5")
            .set("DD_SITE", "datad0g.com")
            .set("DD_INTEGRATION_OPENAI_ENABLED", "false")
            .build()
            .load(AI_GUARD_CONFIG_DESC);

    assertTrue(config.enabled());
    assertEquals(5, config.timeout());
    assertEquals("https://app.datad0g.com/api/v2/ai-guard", config.endpoint());
    assertFalse(config.openAiEnabled());
    assertEquals(
        "AIGuardConfig{DD_AI_GUARD_ENABLED=true, DD_AI_GUARD_ENDPOINT=null, "
            + "DD_AI_GUARD_TIMEOUT=5, DD_SITE=datad0g.com}",
        config.toString());
  }

  @TableTest({
    "scenario   | endpoint                 | expected                                 ",
    "configured | https://ai-guard.example | https://ai-guard.example                 ",
    "blank      | '  '                     | https://app.datadoghq.com/api/v2/ai-guard",
    "unset      |                          | https://app.datadoghq.com/api/v2/ai-guard"
  })
  void derivesEndpoint(@Nullable String endpoint, String expected) {
    Config config = TestConfigs.builder().set("DD_AI_GUARD_ENDPOINT", endpoint).build();

    assertEquals(expected, config.load(AI_GUARD_CONFIG_DESC).endpoint());
  }

  @Test
  void resolvesAndReportsEachKeyOnce() {
    Config config =
        TestConfigs.builder()
            .set("DD_AI_GUARD_ENABLED", "true")
            .set("DD_AI_GUARD_TIMEOUT", "5")
            .reporter(this.reporter)
            .build();

    AIGuardConfig first = AIGuardConfigDescriptor.INSTANCE.create(config);
    AIGuardConfig second = AIGuardConfigDescriptor.INSTANCE.create(config);

    assertEquals(first.toString(), second.toString());
    assertEquals(
        asList(
            "DD_AI_GUARD_ENABLED 1 DEFAULT false",
            "DD_AI_GUARD_ENABLED 2 CODE true",
            "DD_AI_GUARD_ENABLED 3 CODE true",
            "DD_AI_GUARD_ENDPOINT 1 DEFAULT null",
            "DD_AI_GUARD_TIMEOUT 1 DEFAULT 10000",
            "DD_AI_GUARD_TIMEOUT 2 CODE 5",
            "DD_AI_GUARD_TIMEOUT 3 CODE 5",
            "DD_SITE 1 DEFAULT datadoghq.com",
            "DD_TRACE_OPENAI_ENABLED 1 DEFAULT true"),
        this.reporter.reports());
  }

  @Test
  void keepsOneGroupPerConfig() {
    Config config = TestConfigs.builder().build();

    assertSame(config.load(AI_GUARD_CONFIG_DESC), config.load(AI_GUARD_CONFIG_DESC));
    assertNotSame(
        config.load(AI_GUARD_CONFIG_DESC),
        TestConfigs.builder().build().load(AI_GUARD_CONFIG_DESC));
    assertNotSame(
        config.load(AI_GUARD_CONFIG_DESC), AIGuardConfigDescriptor.INSTANCE.create(config));
  }

  @Test
  void keepsBuildTimeGroupInBuildTimeConfig() {
    Config buildTime = TestConfigs.builder().buildTime().build();

    AIGuardConfig config = buildTime.load(AI_GUARD_CONFIG_DESC);

    assertInstanceOf(AIGuardConfigBuildTimeImpl.class, config);
    assertSame(config, buildTime.load(AI_GUARD_CONFIG_DESC));
  }

  @Test
  void buildTimeGroupThrowsOnlyOnRuntimeAccessors() {
    AIGuardConfig config =
        TestConfigs.builder()
            .set("DD_AI_GUARD_ENABLED", "true")
            .set("DD_AI_GUARD_TIMEOUT", "5")
            .buildTime()
            .build()
            .load(AI_GUARD_CONFIG_DESC);

    assertInstanceOf(AIGuardConfigBuildTimeImpl.class, config);
    assertTrue(config.enabled());
    assertTrue(config.openAiEnabled());
    assertEquals("AIGuardConfig{DD_AI_GUARD_ENABLED=true}", config.toString());
    assertRuntimeKeyAtBuildTime("AIGuardConfig.timeout()", "DD_AI_GUARD_TIMEOUT", config::timeout);
    assertRuntimeKeyAtBuildTime("AIGuardConfig.site()", "DD_SITE", config::site);
    assertRuntimeKeyAtBuildTime(
        "AIGuardConfig.configuredEndpoint()", "DD_AI_GUARD_ENDPOINT", config::configuredEndpoint);
  }

  @Test
  void buildTimeGroupComputesDerivedValuesOnFirstAccess() {
    Config buildTime =
        TestConfigs.builder()
            .set("DD_AI_GUARD_ENABLED", "true")
            .set("DD_TRACE_OPENAI_ENABLED", "false")
            .reporter(this.reporter)
            .buildTime()
            .build();
    AIGuardConfig config = buildTime.load(AI_GUARD_CONFIG_DESC);
    int reportsAtCreation = this.reporter.reports().size();

    assertFalse(config.openAiEnabled());
    assertFalse(config.openAiEnabled());
    List<String> reports = this.reporter.reports();
    assertEquals(
        asList(
            "DD_TRACE_OPENAI_ENABLED 1 DEFAULT true",
            "DD_TRACE_OPENAI_ENABLED 2 CODE false",
            "DD_TRACE_OPENAI_ENABLED 3 CODE false"),
        reports.subList(reportsAtCreation, reports.size()));
    assertRuntimeKeyAtBuildTime(
        "AIGuardConfig.configuredEndpoint()", "DD_AI_GUARD_ENDPOINT", config::endpoint);
    assertRuntimeKeyAtBuildTime(
        "AIGuardConfig.configuredEndpoint()",
        "DD_AI_GUARD_ENDPOINT",
        () -> AIGuardConfigDescriptor.INSTANCE.readDerivedValues(config));
  }

  @Test
  void imageRuntimeKeepsBuildTimeValues() {
    Map<String, String> built = new HashMap<>();
    built.put("DD_AI_GUARD_ENABLED", "true");
    built.put("DD_TRACE_OPENAI_ENABLED", "false");
    Config build =
        Config.builder().sources(new MapConfigSource(built, JVM_PROP)).buildTime().build();
    assertFalse(build.load(AI_GUARD_CONFIG_DESC).openAiEnabled());
    FrozenConfig frozen = freeze(build);
    Map<String, String> live = new HashMap<>();
    live.put("DD_AI_GUARD_ENABLED", "false");
    live.put("DD_AI_GUARD_TIMEOUT", "5");
    live.put("DD_TRACE_LANGCHAIN_ENABLED", "false");
    Config image =
        Config.builder()
            .sources(new MapConfigSource(live, ENV))
            .reporter(this.reporter)
            .diagnostics(this.diagnostics)
            .frozenBuildTimeValues(frozen)
            .build();

    AIGuardConfig config = image.load(AI_GUARD_CONFIG_DESC);

    assertInstanceOf(AIGuardConfigImpl.class, config);
    assertTrue(config.enabled());
    assertEquals(5, config.timeout());
    assertFalse(config.openAiEnabled());
    assertFalse(config.integrationToggles().get("langchain", true));
    assertEquals(
        asList(
            "DD_AI_GUARD_ENABLED 1 DEFAULT false",
            "DD_AI_GUARD_ENABLED 2 JVM_PROP true",
            "DD_AI_GUARD_ENABLED 3 JVM_PROP true"),
        this.reporter.reports().subList(0, 3));
    assertEquals(singletonList("ignored DD_AI_GUARD_ENABLED true false"), this.diagnostics.events);
  }

  @Test
  void describesItsBindings() {
    AIGuardConfigDescriptor descriptor = AIGuardConfigDescriptor.INSTANCE;

    assertEquals(AIGuardConfig.class, descriptor.groupType());
    assertEquals(RUNTIME, descriptor.lifecycle());
    List<String> keys = new ArrayList<>();
    for (KeySpec<?> key : descriptor.keys()) {
      keys.add(key.name() + " " + key.lifecycle() + " " + key.binding());
    }
    assertEquals(
        asList(
            "DD_AI_GUARD_ENABLED BUILD_TIME AIGuardConfig.enabled()",
            "DD_AI_GUARD_ENDPOINT RUNTIME AIGuardConfig.configuredEndpoint()",
            "DD_AI_GUARD_TIMEOUT RUNTIME AIGuardConfig.timeout()",
            "DD_SITE RUNTIME AIGuardConfig.site()"),
        keys);
    assertEquals(1, descriptor.families().size());
    assertEquals("DD_TRACE_{name}_ENABLED", descriptor.families().get(0).pattern());
    assertEquals(BUILD_TIME, descriptor.families().get(0).lifecycle());
    descriptor.readDerivedValues(TestConfigs.create(AI_GUARD_CONFIG_DESC));
  }
}
