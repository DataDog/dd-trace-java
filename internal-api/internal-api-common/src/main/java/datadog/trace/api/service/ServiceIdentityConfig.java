package datadog.trace.api.service;

import static datadog.config.Resolution.MERGE;
import static java.util.Collections.unmodifiableMap;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import datadog.config.Derived;
import java.util.HashMap;
import java.util.Map;
import javax.annotation.Nullable;

/**
 * The service identity the user configured: the service name, the environment, the version and the
 * global tags. It holds no detected value: {@link ServiceNaming} combines it with the detected
 * environment to give the final service name.
 */
@ConfigGroup
public abstract class ServiceIdentityConfig {
  /** The key of the service identity settings, to load them from a config. */
  public static final ConfigGroupKey<ServiceIdentityConfig> SERVICE_IDENTITY_CONFIG_DESC =
      ServiceIdentityConfigDescriptor.INSTANCE;

  static final String SERVICE_TAG = "service";
  static final String ENV_TAG = "env";
  static final String VERSION_TAG = "version";

  /**
   * Returns the service name the user configured, with {@code DD_SERVICE} or its alias {@code
   * DD_SERVICE_NAME}, which the OpenTelemetry settings can also give.
   *
   * @return the configured service name, or {@code null} if none is configured
   */
  @ConfigKey("DD_SERVICE")
  @Nullable
  public abstract String configuredServiceName();

  /**
   * Tells whether the configured service name comes from the user.
   *
   * @return {@code false} when a parent process passed down a service name it had detected
   */
  @ConfigKey("DD_SERVICE_NAME_SET_BY_USER")
  abstract boolean setByUserFlag();

  @ConfigKey("DD_ENV")
  abstract String configuredEnv();

  @ConfigKey("DD_VERSION")
  abstract String configuredVersion();

  @ConfigKey(value = "DD_TRACE_GLOBAL_TAGS", resolution = MERGE)
  @Nullable
  abstract Map<String, String> configuredGlobalTags();

  @ConfigKey(value = "DD_TRACE_TAGS", resolution = MERGE)
  @Nullable
  abstract Map<String, String> configuredTags();

  /**
   * Returns the primary tag, which groups the services of an application.
   *
   * @return the primary tag, or {@code null} if none is configured
   */
  @ConfigKey("DD_PRIMARY_TAG")
  @Nullable
  public abstract String primaryTag();

  /**
   * Tells whether the user set the service name, rather than a parent process passing down the name
   * it had detected.
   *
   * @return {@code true} if the user set the service name
   */
  @Derived
  public boolean serviceNameSetByUser() {
    return configuredServiceName() != null && setByUserFlag();
  }

  /**
   * Returns the global tags: the legacy global tags, then {@code DD_TRACE_TAGS} or its alias {@code
   * DD_TAGS}, then {@code DD_ENV} and {@code DD_VERSION} when set. The {@code service} entry is
   * dropped when the user set the service name, which wins over it.
   *
   * @return the unmodifiable tags
   */
  @Derived
  public Map<String, String> tags() {
    Map<String, String> tags = new HashMap<>();
    Map<String, String> globalTags = configuredGlobalTags();
    if (globalTags != null) {
      tags.putAll(globalTags);
    }
    Map<String, String> configuredTags = configuredTags();
    if (configuredTags != null) {
      tags.putAll(configuredTags);
    }
    if (serviceNameSetByUser()) {
      tags.remove(SERVICE_TAG);
    }
    putIfNotEmpty(tags, ENV_TAG, configuredEnv());
    putIfNotEmpty(tags, VERSION_TAG, configuredVersion());
    return unmodifiableMap(tags);
  }

  /**
   * Returns the environment: {@code DD_ENV}, else the {@code env} entry of the global tags.
   *
   * @return the environment, empty if none is configured
   */
  @Derived
  public String env() {
    return tagOrEmpty(ENV_TAG);
  }

  /**
   * Returns the version: {@code DD_VERSION}, else the {@code version} entry of the global tags.
   *
   * @return the version, empty if none is configured
   */
  @Derived
  public String version() {
    return tagOrEmpty(VERSION_TAG);
  }

  private String tagOrEmpty(String tag) {
    String value = tags().get(tag);
    return value != null ? value : "";
  }

  private static void putIfNotEmpty(Map<String, String> tags, String tag, String value) {
    if (!value.isEmpty()) {
      tags.put(tag, value);
    }
  }
}
