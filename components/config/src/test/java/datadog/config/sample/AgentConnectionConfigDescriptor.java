package datadog.config.sample;

import static datadog.config.Lifecycle.RUNTIME;
import static datadog.config.internal.ConfigInternals.isBuildTime;
import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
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
final class AgentConnectionConfigDescriptor implements GroupDescriptor<AgentConnectionConfig> {
  static final KeySpec<String> CONFIGURED_URL =
      KeySpec.builder("DD_TRACE_AGENT_URL", Conversion.STRING)
          .lifecycle(RUNTIME)
          .binding("AgentConnectionConfig.configuredUrl()")
          .build();
  static final KeySpec<String> CONFIGURED_HOST =
      KeySpec.builder("DD_AGENT_HOST", Conversion.STRING)
          .lifecycle(RUNTIME)
          .binding("AgentConnectionConfig.configuredHost()")
          .build();

  private static final List<KeySpec<?>> KEYS =
      unmodifiableList(asList(CONFIGURED_URL, CONFIGURED_HOST));

  static final AgentConnectionConfigDescriptor INSTANCE = new AgentConnectionConfigDescriptor();

  private AgentConnectionConfigDescriptor() {}

  @Override
  public AgentConnectionConfig create(Config config) {
    return isBuildTime(config)
        ? new AgentConnectionConfigBuildTimeImpl(config)
        : new AgentConnectionConfigImpl(config);
  }

  @Override
  public Class<AgentConnectionConfig> groupType() {
    return AgentConnectionConfig.class;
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
    return emptyList();
  }

  @Override
  public void readDerivedValues(AgentConnectionConfig group) {
    group.url();
    group.host();
  }
}
