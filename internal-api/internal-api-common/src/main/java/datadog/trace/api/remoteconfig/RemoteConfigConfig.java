package datadog.trace.api.remoteconfig;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import datadog.config.Derived;
import datadog.environment.EnvironmentVariables;
import javax.annotation.Nullable;

/**
 * The Remote Configuration settings: the product switch, where and how often the poller fetches the
 * configurations, and how it checks them.
 */
@ConfigGroup
public abstract class RemoteConfigConfig {
  /** The key of the Remote Configuration settings, to load them from a config. */
  public static final ConfigGroupKey<RemoteConfigConfig> REMOTE_CONFIG_CONFIG_DESC =
      RemoteConfigConfigDescriptor.INSTANCE;

  // TODO(CFG-3) Declare no default in the registry: Remote Configuration is off in AWS Lambda.
  //  Until then, the key defaults to unset and telemetry reports a null default.
  @ConfigKey(value = "DD_REMOTE_CONFIGURATION_ENABLED", defaultMethod = "unsetBoolean")
  @Nullable
  abstract Boolean configuredEnabled();

  /**
   * Tells whether the poller checks the integrity of the configurations.
   *
   * @return whether the integrity check is enabled
   */
  @ConfigKey("DD_REMOTE_CONFIG_INTEGRITY_CHECK_ENABLED")
  public abstract boolean integrityCheckEnabled();

  /**
   * Returns the URL the poller fetches the configurations from.
   *
   * @return the URL, or {@code null} to discover it from the Agent
   */
  @ConfigKey("DD_REMOTE_CONFIG_URL")
  @Nullable
  public abstract String url();

  /**
   * Returns the interval between two polls.
   *
   * @return the interval, in seconds
   */
  @ConfigKey("DD_REMOTE_CONFIG_POLL_INTERVAL_SECONDS")
  public abstract float pollIntervalSeconds();

  /**
   * Returns the largest size of a configuration response.
   *
   * @return the size, in KiB
   */
  @ConfigKey("DD_REMOTE_CONFIG_MAX_PAYLOAD_SIZE")
  public abstract int maxPayloadSize();

  /**
   * Returns the id of the key that signs the targets.
   *
   * @return the key id
   */
  @ConfigKey("DD_RC_TARGETS_KEY_ID")
  public abstract String targetsKeyId();

  /**
   * Returns the public key that signs the targets.
   *
   * @return the key, hex encoded
   */
  @ConfigKey("DD_RC_TARGETS_KEY")
  public abstract String targetsKey();

  /**
   * Returns the largest number of extra services reported to Remote Configuration.
   *
   * @return the number of services
   */
  @ConfigKey("DD_REMOTE_CONFIG_MAX_EXTRA_SERVICES")
  public abstract int maxExtraServices();

  /**
   * Returns the product switch, off by default in AWS Lambda, where the Datadog Lambda extension
   * serves no Remote Configuration.
   *
   * @return whether Remote Configuration is enabled
   */
  @Derived
  public boolean enabled() {
    Boolean enabled = configuredEnabled();
    return enabled != null
        ? enabled
        : EnvironmentVariables.getOrDefault("AWS_LAMBDA_FUNCTION_NAME", "").isEmpty();
  }

  /**
   * Returns the largest size of a configuration response.
   *
   * @return the size, in bytes
   */
  @Derived
  public long maxPayloadSizeBytes() {
    return maxPayloadSize() * 1024L;
  }

  @Nullable
  static Boolean unsetBoolean() {
    return null;
  }
}
