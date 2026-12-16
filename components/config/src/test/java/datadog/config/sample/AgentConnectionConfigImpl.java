package datadog.config.sample;

import static datadog.config.internal.ConfigInternals.describe;
import static datadog.config.internal.ConfigInternals.resolve;
import static datadog.config.sample.AgentConnectionConfigDescriptor.CONFIGURED_HOST;
import static datadog.config.sample.AgentConnectionConfigDescriptor.CONFIGURED_URL;

import datadog.config.Config;
import datadog.config.internal.Generated;
import javax.annotation.Nullable;

@Generated
final class AgentConnectionConfigImpl extends AgentConnectionConfig {
  @Nullable private final String configuredUrl;
  @Nullable private final String configuredHost;
  private final String url;
  private final String host;

  AgentConnectionConfigImpl(Config config) {
    Staging staging = new Staging(config);
    this.configuredUrl = staging.configuredUrl;
    this.configuredHost = staging.configuredHost;
    this.url = staging.url();
    this.host = staging.host();
  }

  @Nullable
  @Override
  String configuredUrl() {
    return this.configuredUrl;
  }

  @Nullable
  @Override
  String configuredHost() {
    return this.configuredHost;
  }

  @Override
  public String url() {
    return this.url;
  }

  @Override
  public String host() {
    return this.host;
  }

  @Override
  public String toString() {
    return describe(
        "AgentConnectionConfig",
        CONFIGURED_URL,
        this.configuredUrl,
        CONFIGURED_HOST,
        this.configuredHost);
  }

  @Generated
  private static final class Staging extends AgentConnectionConfig {
    @Nullable final String configuredUrl;
    @Nullable final String configuredHost;
    private String url;
    private boolean urlComputed;
    private String host;
    private boolean hostComputed;

    Staging(Config config) {
      this.configuredUrl = resolve(config, CONFIGURED_URL);
      this.configuredHost = resolve(config, CONFIGURED_HOST);
    }

    @Nullable
    @Override
    String configuredUrl() {
      return this.configuredUrl;
    }

    @Nullable
    @Override
    String configuredHost() {
      return this.configuredHost;
    }

    @Override
    public String url() {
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
    public String host() {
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
  }
}
