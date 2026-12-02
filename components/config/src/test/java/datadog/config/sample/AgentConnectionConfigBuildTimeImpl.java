package datadog.config.sample;

import static datadog.config.internal.ConfigInternals.describe;
import static datadog.config.internal.ConfigInternals.runtimeKeyAtBuildTime;
import static datadog.config.sample.AgentConnectionConfigDescriptor.CONFIGURED_HOST;
import static datadog.config.sample.AgentConnectionConfigDescriptor.CONFIGURED_URL;

import datadog.config.Config;
import datadog.config.internal.Generated;
import javax.annotation.Nullable;

@Generated
final class AgentConnectionConfigBuildTimeImpl extends AgentConnectionConfig {
  private String url;
  private boolean urlComputed;
  private String host;
  private boolean hostComputed;

  @SuppressWarnings("unused")
  AgentConnectionConfigBuildTimeImpl(Config config) {}

  @Nullable
  @Override
  String configuredUrl() {
    throw runtimeKeyAtBuildTime(CONFIGURED_URL);
  }

  @Nullable
  @Override
  String configuredHost() {
    throw runtimeKeyAtBuildTime(CONFIGURED_HOST);
  }

  @Override
  public synchronized String url() {
    if (!this.urlComputed) {
      String value = super.url();
      if (value == null) {
        throw new NullPointerException(
            "AgentConnectionConfig.url() returned null but is not annotated @Nullable");
      }
      this.url = value;
      this.urlComputed = true;
    }
    return this.url;
  }

  @Override
  public synchronized String host() {
    if (!this.hostComputed) {
      String value = super.host();
      if (value == null) {
        throw new NullPointerException(
            "AgentConnectionConfig.host() returned null but is not annotated @Nullable");
      }
      this.host = value;
      this.hostComputed = true;
    }
    return this.host;
  }

  @Override
  public String toString() {
    return describe("AgentConnectionConfig");
  }
}
