package datadog.trace.api.rum;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import datadog.trace.api.rum.RumInjectorConfig.PrivacyLevel;
import javax.annotation.Nullable;

/**
 * The settings of the RUM browser SDK that the injected snippet initializes, as set. {@link
 * RumInjectorConfig} validates them; unset values are left out of the snippet.
 */
@ConfigGroup
public abstract class RumSdkConfig {
  /** The key of the RUM SDK settings, to load them from a config. */
  public static final ConfigGroupKey<RumSdkConfig> RUM_SDK_CONFIG_DESC =
      RumSdkConfigDescriptor.INSTANCE;

  /**
   * Returns the RUM application ID.
   *
   * @return the application ID, or {@code null} if unset
   */
  @ConfigKey("DD_RUM_APPLICATION_ID")
  @Nullable
  public abstract String applicationId();

  /**
   * Returns the client token that authenticates the SDK requests.
   *
   * @return the client token, or {@code null} if unset
   */
  @ConfigKey("DD_RUM_CLIENT_TOKEN")
  @Nullable
  public abstract String clientToken();

  /**
   * Returns the Datadog site the SDK sends its data to.
   *
   * @return the site, or {@code null} if unset
   */
  @ConfigKey("DD_RUM_SITE")
  @Nullable
  public abstract String site();

  /**
   * Returns the service of the monitored application.
   *
   * @return the service, or {@code null} if unset
   */
  @ConfigKey("DD_RUM_SERVICE")
  @Nullable
  public abstract String service();

  /**
   * Returns the environment of the monitored application.
   *
   * @return the environment, or {@code null} if unset
   */
  @ConfigKey("DD_RUM_ENVIRONMENT")
  @Nullable
  public abstract String environment();

  /**
   * Returns the major version of the SDK.
   *
   * @return the major version
   */
  @ConfigKey("DD_RUM_MAJOR_VERSION")
  public abstract int majorVersion();

  /**
   * Returns the version of the monitored application.
   *
   * @return the version, or {@code null} if unset
   */
  @ConfigKey("DD_RUM_VERSION")
  @Nullable
  public abstract String version();

  /**
   * Tells whether the SDK collects the user actions.
   *
   * @return whether the user interactions are tracked, or {@code null} if unset
   */
  // TODO(CFG-5) Declare no default in the registry, which declares false: an unset value is left
  //  out of the snippet. Until then, the key defaults to unset.
  @ConfigKey(value = "DD_RUM_TRACK_USER_INTERACTION", defaultMethod = "unsetBoolean")
  @Nullable
  public abstract Boolean trackUserInteractions();

  /**
   * Tells whether the SDK collects the resource events.
   *
   * @return whether the resources are tracked, or {@code null} if unset
   */
  // TODO(CFG-5) Declare no default in the registry, which declares false: an unset value is left
  //  out of the snippet. Until then, the key defaults to unset.
  @ConfigKey(value = "DD_RUM_TRACK_RESOURCES", defaultMethod = "unsetBoolean")
  @Nullable
  public abstract Boolean trackResources();

  /**
   * Tells whether the SDK collects the long task events.
   *
   * @return whether the long tasks are tracked, or {@code null} if unset
   */
  // TODO(CFG-5) Declare no default in the registry, which declares false: an unset value is left
  //  out of the snippet. Until then, the key defaults to unset.
  @ConfigKey(value = "DD_RUM_TRACK_LONG_TASKS", defaultMethod = "unsetBoolean")
  @Nullable
  public abstract Boolean trackLongTasks();

  /**
   * Returns the privacy level of the data the SDK collects.
   *
   * @return the privacy level, or {@code null} if unset
   */
  @ConfigKey("DD_RUM_DEFAULT_PRIVACY_LEVEL")
  @Nullable
  public abstract PrivacyLevel defaultPrivacyLevel();

  /**
   * Returns the percentage of the user sessions that are tracked.
   *
   * @return the percentage, or {@code null} if unset
   */
  // TODO(CFG-5) Declare no default in the registry, which declares 0.0: the snippet needs either
  //  both sample rates or a remote configuration ID. Until then, the key defaults to unset.
  @ConfigKey(value = "DD_RUM_SESSION_SAMPLE_RATE", defaultMethod = "unsetFloat")
  @Nullable
  public abstract Float sessionSampleRate();

  /**
   * Returns the percentage of the tracked sessions that include Session Replay data.
   *
   * @return the percentage, or {@code null} if unset
   */
  // TODO(CFG-5) Declare no default in the registry, which declares 0.0: the snippet needs either
  //  both sample rates or a remote configuration ID. Until then, the key defaults to unset.
  @ConfigKey(value = "DD_RUM_SESSION_REPLAY_SAMPLE_RATE", defaultMethod = "unsetFloat")
  @Nullable
  public abstract Float sessionReplaySampleRate();

  /**
   * Returns the identifier of the remote configuration of the SDK.
   *
   * @return the identifier, or {@code null} if unset
   */
  @ConfigKey("DD_RUM_REMOTE_CONFIGURATION_ID")
  @Nullable
  public abstract String remoteConfigurationId();

  @Nullable
  static Boolean unsetBoolean() {
    return null;
  }

  @Nullable
  static Float unsetFloat() {
    return null;
  }
}
