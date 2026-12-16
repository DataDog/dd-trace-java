package datadog.config.sample;

import static datadog.config.internal.ConfigInternals.describe;
import static datadog.config.internal.ConfigInternals.family;
import static datadog.config.internal.ConfigInternals.resolve;
import static datadog.config.internal.ConfigInternals.runtimeKeyAtBuildTime;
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
final class AIGuardConfigBuildTimeImpl extends AIGuardConfig {
  private final boolean enabled;
  private final KeyFamily<Boolean> integrationToggles;
  private String endpoint;
  private boolean endpointComputed;
  private boolean openAiEnabled;
  private boolean openAiEnabledComputed;

  AIGuardConfigBuildTimeImpl(Config config) {
    this.enabled = resolve(config, ENABLED);
    this.integrationToggles = family(config, INTEGRATION_TOGGLES);
  }

  @Override
  public boolean enabled() {
    return this.enabled;
  }

  @Nullable
  @Override
  String configuredEndpoint() {
    throw runtimeKeyAtBuildTime(CONFIGURED_ENDPOINT);
  }

  @Override
  public int timeout() {
    throw runtimeKeyAtBuildTime(TIMEOUT);
  }

  @Override
  String site() {
    throw runtimeKeyAtBuildTime(SITE);
  }

  @Override
  KeyFamily<Boolean> integrationToggles() {
    return this.integrationToggles;
  }

  @Override
  public synchronized String endpoint() {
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
  public synchronized boolean openAiEnabled() {
    if (!this.openAiEnabledComputed) {
      boolean value = super.openAiEnabled();
      this.openAiEnabled = value;
      this.openAiEnabledComputed = true;
    }
    return this.openAiEnabled;
  }

  @Override
  public String toString() {
    return describe("AIGuardConfig", ENABLED, this.enabled);
  }
}
