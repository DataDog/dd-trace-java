package datadog.trace.api.appsec;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import datadog.config.Derived;
import javax.annotation.Nullable;

/** The Software Composition Analysis settings: the product switch and the tracking limit. */
@ConfigGroup
public abstract class ScaConfig {
  /** The key of the Software Composition Analysis settings, to load them from a config. */
  public static final ConfigGroupKey<ScaConfig> SCA_CONFIG_DESC = ScaConfigDescriptor.INSTANCE;

  /**
   * Returns the product switch, as set.
   *
   * @return whether Software Composition Analysis is enabled, or {@code null} if unset
   */
  @ConfigKey("DD_APPSEC_SCA_ENABLED")
  @Nullable
  public abstract Boolean configuredEnabled();

  /**
   * Returns the largest number of dependencies whose vulnerabilities are tracked.
   *
   * @return the number of dependencies
   */
  @ConfigKey("DD_APPSEC_SCA_MAX_TRACKED_DEPENDENCIES")
  public abstract int maxTrackedDependencies();

  /**
   * Tells whether Software Composition Analysis is enabled.
   *
   * @return {@code true} only if the switch is set to true
   */
  @Derived
  public boolean enabled() {
    return Boolean.TRUE.equals(configuredEnabled());
  }
}
