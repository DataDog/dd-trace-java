package datadog.config.sample;

import static datadog.config.Lifecycle.BUILD_TIME;
import static datadog.config.Lifecycle.RUNTIME;
import static datadog.config.internal.ConfigInternals.isBuildTime;
import static java.util.Arrays.asList;
import static java.util.Collections.singletonList;
import static java.util.Collections.unmodifiableList;

import datadog.config.Config;
import datadog.config.Lifecycle;
import datadog.config.internal.Conversion;
import datadog.config.internal.FamilySpec;
import datadog.config.internal.Generated;
import datadog.config.internal.GroupDescriptor;
import datadog.config.internal.KeySpec;
import java.util.List;

@Generated
final class AIGuardConfigDescriptor implements GroupDescriptor<AIGuardConfig> {
  static final KeySpec<Boolean> ENABLED =
      KeySpec.builder("DD_AI_GUARD_ENABLED", Conversion.BOOLEAN)
          .defaultValue(false)
          .lifecycle(BUILD_TIME)
          .binding("AIGuardConfig.enabled()")
          .build();
  static final KeySpec<String> CONFIGURED_ENDPOINT =
      KeySpec.builder("DD_AI_GUARD_ENDPOINT", Conversion.STRING)
          .lifecycle(RUNTIME)
          .binding("AIGuardConfig.configuredEndpoint()")
          .build();
  static final KeySpec<Integer> TIMEOUT =
      KeySpec.builder("DD_AI_GUARD_TIMEOUT", Conversion.INTEGER)
          .defaultValue(10000)
          .lifecycle(RUNTIME)
          .binding("AIGuardConfig.timeout()")
          .build();
  static final KeySpec<String> SITE =
      KeySpec.builder("DD_SITE", Conversion.STRING)
          .defaultValue("datadoghq.com")
          .lifecycle(RUNTIME)
          .binding("AIGuardConfig.site()")
          .build();
  static final FamilySpec<Boolean> INTEGRATION_TOGGLES =
      FamilySpec.builder("DD_TRACE_{name}_ENABLED", Conversion.BOOLEAN)
          .member(
              "DD_TRACE_OPENAI_ENABLED",
              "DD_TRACE_INTEGRATION_OPENAI_ENABLED",
              "DD_INTEGRATION_OPENAI_ENABLED")
          .member(
              "DD_TRACE_LANGCHAIN_ENABLED",
              "DD_TRACE_INTEGRATION_LANGCHAIN_ENABLED",
              "DD_INTEGRATION_LANGCHAIN_ENABLED")
          .lifecycle(BUILD_TIME)
          .binding("AIGuardConfig.integrationToggles()")
          .build();

  private static final List<KeySpec<?>> KEYS =
      unmodifiableList(asList(ENABLED, CONFIGURED_ENDPOINT, TIMEOUT, SITE));
  private static final List<FamilySpec<?>> FAMILIES = singletonList(INTEGRATION_TOGGLES);

  static final AIGuardConfigDescriptor INSTANCE = new AIGuardConfigDescriptor();

  private AIGuardConfigDescriptor() {}

  @Override
  public AIGuardConfig create(Config config) {
    return isBuildTime(config)
        ? new AIGuardConfigBuildTimeImpl(config)
        : new AIGuardConfigImpl(config);
  }

  @Override
  public Class<AIGuardConfig> groupType() {
    return AIGuardConfig.class;
  }

  @Override
  public Lifecycle lifecycle() {
    return RUNTIME;
  }

  @Override
  public List<KeySpec<?>> keys() {
    return KEYS;
  }

  @Override
  public List<FamilySpec<?>> families() {
    return FAMILIES;
  }

  @Override
  public void readDerivedValues(AIGuardConfig group) {
    group.endpoint();
    group.openAiEnabled();
  }
}
