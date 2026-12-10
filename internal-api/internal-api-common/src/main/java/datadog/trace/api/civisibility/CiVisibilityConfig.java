package datadog.trace.api.civisibility;

import static datadog.config.Lifecycle.BUILD_TIME;
import static java.util.Arrays.asList;
import static java.util.Collections.emptyMap;
import static java.util.Collections.unmodifiableMap;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import datadog.config.Derived;
import datadog.json.JsonReader;
import datadog.trace.bootstrap.instrumentation.api.Tags;
import datadog.trace.util.Strings;
import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URISyntaxException;
import java.net.URL;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The CI Visibility (Test Optimization) settings: the activation, the agentless mode and its
 * intakes, the session and module identity, the repository index, the caches, the telemetry and the
 * local payload files. The activation decides which instrumentations are applied, and the ScalaTest
 * fork monitor switch decides whether its instrumentation is, so they are build-time.
 */
@ConfigGroup
public abstract class CiVisibilityConfig {
  private static final Logger log = LoggerFactory.getLogger(CiVisibilityConfig.class);

  private static final Set<String> OVERRIDABLE_RUNTIME_TAGS =
      new HashSet<>(
          asList(
              Tags.OS_PLATFORM,
              Tags.OS_ARCHITECTURE,
              Tags.OS_VERSION,
              Tags.RUNTIME_NAME,
              Tags.RUNTIME_VERSION,
              Tags.RUNTIME_VENDOR));
  private static final int MAX_RUNTIME_TAGS_NESTING_DEPTH = 64;

  /** The key of the CI Visibility settings, to load them from a config. */
  public static final ConfigGroupKey<CiVisibilityConfig> CI_VISIBILITY_CONFIG_DESC =
      CiVisibilityConfigDescriptor.INSTANCE;

  /**
   * Tells whether CI Visibility is enabled, as set. {@code InstrumenterConfig} disables it in
   * native images.
   *
   * @return whether CI Visibility is enabled
   */
  @ConfigKey(value = "DD_CIVISIBILITY_ENABLED", lifecycle = BUILD_TIME)
  public abstract boolean enabled();

  /**
   * Tells whether the ScalaTest fork monitor is applied.
   *
   * @return whether the ScalaTest fork monitor is enabled
   */
  @ConfigKey(value = "DD_CIVISIBILITY_SCALATEST_FORK_MONITOR_ENABLED", lifecycle = BUILD_TIME)
  public abstract boolean scalatestForkMonitorEnabled();

  /**
   * Tells whether the test spans are sanitized before they are sent.
   *
   * @return whether the trace sanitation is enabled
   */
  @ConfigKey("DD_CIVISIBILITY_TRACE_SANITATION_ENABLED")
  public abstract boolean traceSanitationEnabled();

  /**
   * Tells whether the test events are sent to the intake without the Datadog Agent.
   *
   * @return whether the agentless mode is enabled
   */
  @ConfigKey("DD_CIVISIBILITY_AGENTLESS_ENABLED")
  public abstract boolean agentlessEnabled();

  @ConfigKey("DD_CIVISIBILITY_AGENTLESS_URL")
  @Nullable
  abstract String configuredAgentlessUrl();

  @ConfigKey("DD_CIVISIBILITY_INTAKE_AGENTLESS_URL")
  @Nullable
  abstract String configuredIntakeAgentlessUrl();

  /**
   * Tells whether the source file and lines of the tests are reported.
   *
   * @return whether the source data is enabled
   */
  @ConfigKey("DD_CIVISIBILITY_SOURCE_DATA_ENABLED")
  public abstract boolean sourceDataEnabled();

  /**
   * Tells whether the CI provider information is read from the environment.
   *
   * @return whether the CI provider integration is enabled
   */
  @ConfigKey("DD_CIVISIBILITY_CIPROVIDER_INTEGRATION_ENABLED")
  public abstract boolean ciProviderIntegrationEnabled();

  /**
   * Tells whether the repository index checks for duplicate keys.
   *
   * @return whether the duplicate key check is enabled
   */
  @ConfigKey("DD_CIVISIBILITY_REPO_INDEX_DUPLICATE_KEY_CHECK_ENABLED")
  public abstract boolean repoIndexDuplicateKeyCheckEnabled();

  /**
   * Tells whether the repository index follows the symbolic links.
   *
   * @return whether the symbolic links are followed
   */
  @ConfigKey("DD_CIVISIBILITY_REPO_INDEX_FOLLOW_SYMLINKS")
  public abstract boolean repoIndexFollowSymlinks();

  /**
   * Returns the names of the folders that hold the resources and the sources.
   *
   * @return the folder names
   */
  @ConfigKey("DD_CIVISIBILITY_RESOURCE_FOLDER_NAMES")
  public abstract List<String> resourceFolderNames();

  /**
   * Returns the timeout of the requests to the backend API.
   *
   * @return the timeout, in milliseconds
   */
  @ConfigKey("DD_CIVISIBILITY_BACKEND_API_TIMEOUT_MILLIS")
  public abstract long backendApiTimeoutMillis();

  /**
   * Returns the size of the caches of the execution settings.
   *
   * @return the number of entries
   */
  @ConfigKey("DD_CIVISIBILITY_EXECUTION_SETTINGS_CACHE_SIZE")
  public abstract int executionSettingsCacheSize();

  /**
   * Returns the size of the cache of the JVM information.
   *
   * @return the number of entries
   */
  @ConfigKey("DD_CIVISIBILITY_JVM_INFO_CACHE_SIZE")
  public abstract int jvmInfoCacheSize();

  /**
   * Returns the version of the tracer that the build system injected in the tests.
   *
   * @return the version, or {@code null} if no tracer was injected
   */
  @ConfigKey("DD_CIVISIBILITY_INJECTED_TRACER_VERSION")
  @Nullable
  public abstract String injectedTracerVersion();

  /**
   * Returns the name of the test session.
   *
   * @return the name, or {@code null} if unset
   */
  @ConfigKey("DD_TEST_SESSION_NAME")
  @Nullable
  public abstract String sessionName();

  /**
   * Returns the name of the test module.
   *
   * @return the name, or {@code null} if unset
   */
  @ConfigKey("DD_CIVISIBILITY_MODULE_NAME")
  @Nullable
  public abstract String moduleName();

  /**
   * Returns the command that runs the tests.
   *
   * @return the command, or {@code null} if unset
   */
  @ConfigKey("DD_CIVISIBILITY_TEST_COMMAND")
  @Nullable
  public abstract String testCommand();

  /**
   * Tells whether the CI Visibility telemetry is reported.
   *
   * @return whether the telemetry is enabled
   */
  @ConfigKey("DD_CIVISIBILITY_TELEMETRY_ENABLED")
  public abstract boolean telemetryEnabled();

  /**
   * Returns how long a browser test waits for the RUM data to be flushed.
   *
   * @return the wait, in milliseconds
   */
  @ConfigKey("DD_CIVISIBILITY_RUM_FLUSH_WAIT_MILLIS")
  public abstract long rumFlushWaitMillis();

  @ConfigKey("DD_CIVISIBILITY_AUTO_INSTRUMENTATION_PROVIDER")
  @Nullable
  abstract String autoInstrumentationProvider();

  /**
   * Returns the manifest file that enables reading the configuration from local files.
   *
   * @return the file path, or {@code null} if unset
   */
  @ConfigKey("DD_TEST_OPTIMIZATION_MANIFEST_FILE")
  @Nullable
  public abstract String manifestFile();

  /**
   * Tells whether the payloads are written to files instead of being sent.
   *
   * @return whether the payloads are written to files
   */
  @ConfigKey("DD_TEST_OPTIMIZATION_PAYLOADS_IN_FILES")
  public abstract boolean payloadsInFiles();

  @ConfigKey("DD_TEST_OPTIMIZATION_RUNTIME_TAGS")
  @Nullable
  abstract String configuredRuntimeTags();

  /**
   * Returns the URL of the agentless intake of the test events.
   *
   * @return the URL, or {@code null} for the default one or if the set URL is invalid
   */
  @Derived
  @Nullable
  public String agentlessUrl() {
    return validUrl(configuredAgentlessUrl());
  }

  /**
   * Returns the URL of the agentless CI intake.
   *
   * @return the URL, or {@code null} for the default one or if the set URL is invalid
   */
  @Derived
  @Nullable
  public String intakeAgentlessUrl() {
    return validUrl(configuredIntakeAgentlessUrl());
  }

  /**
   * Tells whether the tracer was injected by an auto-instrumentation provider.
   *
   * @return whether a provider is set
   */
  @Derived
  public boolean autoInjected() {
    return Strings.isNotBlank(autoInstrumentationProvider());
  }

  /**
   * Returns the OS and runtime tags that override the detected ones.
   *
   * @return the unmodifiable tags, keyed by tag name, empty if unset or invalid
   */
  @Derived
  public Map<String, String> runtimeTags() {
    return parseRuntimeTags(configuredRuntimeTags());
  }

  @Nullable
  private static String validUrl(@Nullable String url) {
    if (url == null || url.isEmpty()) {
      return null;
    }
    try {
      new URL(url).toURI();
      return url;
    } catch (MalformedURLException | URISyntaxException ex) {
      log.error("Cannot parse URL '{}', skipping", url);
      return null;
    }
  }

  private static Map<String, String> parseRuntimeTags(@Nullable String configuredTags) {
    if (configuredTags == null || configuredTags.trim().isEmpty()) {
      return emptyMap();
    }

    Object parsed = null;
    if (!isNestedDeeperThan(configuredTags, MAX_RUNTIME_TAGS_NESTING_DEPTH)) {
      try (JsonReader reader = new JsonReader(configuredTags)) {
        parsed = reader.nextValue();
      } catch (IOException | RuntimeException e) {
        // reported below as an invalid value
      }
    }
    if (!(parsed instanceof Map)) {
      log.warn(
          "Invalid DD_TEST_OPTIMIZATION_RUNTIME_TAGS value '{}'; expected a JSON object",
          configuredTags);
      return emptyMap();
    }

    Map<String, String> tags = new HashMap<>();
    for (Map.Entry<?, ?> parsedTag : ((Map<?, ?>) parsed).entrySet()) {
      Object tag = parsedTag.getKey();
      Object value = parsedTag.getValue();
      if (OVERRIDABLE_RUNTIME_TAGS.contains(tag) && value instanceof String) {
        String trimmedValue =
            Strings.truncate(((String) value).trim(), CIConstants.MAX_META_STRING_VALUE_LENGTH)
                .trim();
        if (!trimmedValue.isEmpty()) {
          tags.put((String) tag, trimmedValue);
        }
      }
    }
    return unmodifiableMap(tags);
  }

  /** Lets the recursive {@link JsonReader#nextValue()} reject deeply nested input safely. */
  private static boolean isNestedDeeperThan(String json, int maxDepth) {
    int depth = 0;
    boolean inString = false;
    for (int i = 0; i < json.length(); i++) {
      char c = json.charAt(i);
      if (inString) {
        if (c == '\\') {
          i++;
        } else if (c == '"') {
          inString = false;
        }
      } else if (c == '"') {
        inString = true;
      } else if (c == '{' || c == '[') {
        if (++depth > maxDepth) {
          return true;
        }
      } else if (c == '}' || c == ']') {
        depth--;
      }
    }
    return false;
  }
}
