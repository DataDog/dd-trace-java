package datadog.config.sample;

import static datadog.config.internal.ConfigInternals.describe;
import static datadog.config.internal.ConfigInternals.family;
import static datadog.config.internal.ConfigInternals.resolve;
import static datadog.config.sample.AIGuardConfigDescriptor.CONFIGURED_ENDPOINT;
import static datadog.config.sample.AIGuardConfigDescriptor.ENABLED;
import static datadog.config.sample.AIGuardConfigDescriptor.INTEGRATION_TOGGLES;
import static datadog.config.sample.AIGuardConfigDescriptor.SITE;
import static datadog.config.sample.AIGuardConfigDescriptor.TIMEOUT;

import datadog.config.Config;
import datadog.config.KeyFamily;
import datadog.config.internal.Generated;
import javax.annotation.Nullable;

@Generated
final class AIGuardConfigImpl extends AIGuardConfig {
  private final boolean enabled;
  @Nullable private final String configuredEndpoint;
  private final int timeout;
  private final String site;
  private final KeyFamily<Boolean> integrationToggles;
  private final String endpoint;
  private final boolean openAiEnabled;

  AIGuardConfigImpl(Config config) {
    Staging staging = new Staging(config);
    this.enabled = staging.enabled;
    this.configuredEndpoint = staging.configuredEndpoint;
    this.timeout = staging.timeout;
    this.site = staging.site;
    this.integrationToggles = staging.integrationToggles;
    this.endpoint = staging.endpoint();
    this.openAiEnabled = staging.openAiEnabled();
  }

  @Override
  public boolean enabled() {
    return this.enabled;
  }

  @Nullable
  @Override
  String configuredEndpoint() {
    return this.configuredEndpoint;
  }

  @Override
  public int timeout() {
    return this.timeout;
  }

  @Override
  String site() {
    return this.site;
  }

  @Override
  KeyFamily<Boolean> integrationToggles() {
    return this.integrationToggles;
  }

  @Override
  public String endpoint() {
    return this.endpoint;
  }

  @Override
  public boolean openAiEnabled() {
    return this.openAiEnabled;
  }

  @Override
  public String toString() {
    return describe(
        "AIGuardConfig",
        ENABLED,
        this.enabled,
        CONFIGURED_ENDPOINT,
        this.configuredEndpoint,
        TIMEOUT,
        this.timeout,
        SITE,
        this.site);
  }

  @Generated
  private static final class Staging extends AIGuardConfig {
    final boolean enabled;
    @Nullable final String configuredEndpoint;
    final int timeout;
    final String site;
    final KeyFamily<Boolean> integrationToggles;
    private String endpoint;
    private boolean endpointComputed;
    private boolean openAiEnabled;
    private boolean openAiEnabledComputed;

    Staging(Config config) {
      this.enabled = resolve(config, ENABLED);
      this.configuredEndpoint = resolve(config, CONFIGURED_ENDPOINT);
      this.timeout = resolve(config, TIMEOUT);
      this.site = resolve(config, SITE);
      this.integrationToggles = family(config, INTEGRATION_TOGGLES);
    }

    @Override
    public boolean enabled() {
      return this.enabled;
    }

    @Nullable
    @Override
    String configuredEndpoint() {
      return this.configuredEndpoint;
    }

    @Override
    public int timeout() {
      return this.timeout;
    }

    @Override
    String site() {
      return this.site;
    }

    @Override
    KeyFamily<Boolean> integrationToggles() {
      return this.integrationToggles;
    }

    @Override
    public String endpoint() {
      if (!this.endpointComputed) {
        String value = super.endpoint();
        if (value == null) {
          throw new NullPointerException(
              "AIGuardConfig.endpoint() returned null but is not annotated @Nullable");
        }
        this.endpoint = value;
        this.endpointComputed = true;
      }
      return this.endpoint;
    }

    @Override
    public boolean openAiEnabled() {
      if (!this.openAiEnabledComputed) {
        boolean value = super.openAiEnabled();
        this.openAiEnabled = value;
        this.openAiEnabledComputed = true;
      }
      return this.openAiEnabled;
    }
  }
}
