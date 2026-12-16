package datadog.trace.api.crashtracking;

import static datadog.config.Resolution.MERGE;
import static java.util.Collections.emptyMap;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import datadog.config.Derived;
import datadog.config.ValueParser;
import java.util.Map;
import javax.annotation.Nullable;

/**
 * The crash tracking settings. The agent reads them when it installs crash tracking, and the crash
 * uploader process when it sends a crash report.
 */
@ConfigGroup
public abstract class CrashTrackingConfig {
  /** The key of the crash tracking settings, to load them from a config. */
  public static final ConfigGroupKey<CrashTrackingConfig> CRASH_TRACKING_CONFIG_DESC =
      CrashTrackingConfigDescriptor.INSTANCE;

  /**
   * Returns the product switch.
   *
   * @return whether crash tracking is enabled
   */
  @ConfigKey("DD_CRASHTRACKING_ENABLED")
  public abstract boolean enabled();

  /**
   * Tells whether crash reports go directly to the Datadog intake rather than through the Agent.
   *
   * @return whether crash tracking is agentless
   */
  @ConfigKey("DD_CRASHTRACKING_AGENTLESS")
  public abstract boolean agentless();

  @ConfigKey(value = "DD_CRASHTRACKING_TAGS", resolution = MERGE)
  @Nullable
  abstract Map<String, String> configuredTags();

  /**
   * Tells whether crash reports are also sent to Error Tracking.
   *
   * @return whether the Error Tracking intake is enabled
   */
  @ConfigKey("DD_CRASHTRACKING_ERRORS_INTAKE_ENABLED")
  public abstract boolean errorsIntakeEnabled();

  /**
   * Tells whether crash reports include extended information.
   *
   * @return whether extended information is enabled
   */
  @ConfigKey("DD_CRASHTRACKING_EXTENDED_INFO_ENABLED")
  public abstract boolean extendedInfoEnabled();

  /**
   * Tells whether crash tracking is installed at startup rather than in the background.
   *
   * @return whether the start is forced first
   */
  @ConfigKey("DD_CRASHTRACKING_DEBUG_START_FORCE_FIRST")
  public abstract boolean startForceFirst();

  // TODO(CFG-3) Declare no default in the registry: an unset value follows the profiler activation
  @ConfigKey(
      value = "DD_CRASHTRACKING_DEBUG_AUTOCONFIG_ENABLE",
      defaultMethod = "defaultAutoconfigEnabled")
  @Nullable
  abstract Boolean configuredAutoconfigEnabled();

  /**
   * Returns the timeout of the crash report uploads.
   *
   * @return the timeout, in seconds
   */
  @ConfigKey("DD_CRASHTRACKING_UPLOAD_TIMEOUT")
  public abstract int uploadTimeout();

  /**
   * Returns the host of the proxy for the crash report uploads.
   *
   * @return the host, or {@code null} for no proxy
   */
  @ConfigKey("DD_CRASHTRACKING_PROXY_HOST")
  @Nullable
  public abstract String proxyHost();

  /**
   * Returns the port of the proxy for the crash report uploads.
   *
   * @return the port, or {@code null} for the default one
   */
  // TODO(CFG-4) Declare an int type in the registry
  @ConfigKey(value = "DD_CRASHTRACKING_PROXY_PORT", parser = PortParser.class)
  @Nullable
  public abstract Integer proxyPort();

  /**
   * Returns the user name of the proxy for the crash report uploads.
   *
   * @return the user name, or {@code null} for none
   */
  @ConfigKey("DD_CRASHTRACKING_PROXY_USERNAME")
  @Nullable
  public abstract String proxyUsername();

  /**
   * Returns the password of the proxy for the crash report uploads.
   *
   * @return the password, or {@code null} for none
   */
  @ConfigKey("DD_CRASHTRACKING_PROXY_PASSWORD")
  @Nullable
  public abstract String proxyPassword();

  /**
   * Returns the tags of the crash reports, merged from every source.
   *
   * @return the unmodifiable tags
   */
  @Derived
  public Map<String, String> tags() {
    Map<String, String> tags = configuredTags();
    return tags != null ? tags : emptyMap();
  }

  /**
   * Tells whether crash tracking first tries to configure the JVM through the native library.
   *
   * @param profilingEnabled whether the profiler is enabled, which gives the default
   * @return the configured value, else {@code profilingEnabled}
   */
  public boolean autoconfigEnabled(boolean profilingEnabled) {
    Boolean enabled = configuredAutoconfigEnabled();
    return enabled != null ? enabled : profilingEnabled;
  }

  @Nullable
  static Boolean defaultAutoconfigEnabled() {
    return null;
  }

  /** Parses the proxy port, declared as a string. */
  public static final class PortParser implements ValueParser<Integer> {
    @Override
    public Integer parse(String value) {
      return Integer.valueOf(value);
    }
  }
}
