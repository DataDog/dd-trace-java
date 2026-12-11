package datadog.trace.api.rum;

import static datadog.config.Lifecycle.BUILD_TIME;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;

/**
 * The activation of the Real User Monitoring injection. It decides which instrumentations are
 * applied, so it is build-time. {@link RumSdkConfig} holds the settings of the injected SDK, which
 * are only read when the injection is enabled.
 */
@ConfigGroup
public abstract class RumConfig {
  /** The key of the RUM activation, to load it from a config. */
  public static final ConfigGroupKey<RumConfig> RUM_CONFIG_DESC = RumConfigDescriptor.INSTANCE;

  /**
   * Tells whether the RUM SDK is injected in the HTML pages.
   *
   * @return whether the RUM injection is enabled
   */
  @ConfigKey(value = "DD_RUM_ENABLED", lifecycle = BUILD_TIME)
  public abstract boolean enabled();
}
