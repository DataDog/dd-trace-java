package datadog.trace.api.naming;

import static datadog.config.Lifecycle.BUILD_TIME;
import static datadog.config.Resolution.MERGE;
import static datadog.trace.api.naming.SpanNaming.SCHEMA_MAX_VERSION;
import static datadog.trace.api.naming.SpanNaming.SCHEMA_MIN_VERSION;
import static java.util.Collections.emptyMap;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import datadog.config.Derived;
import datadog.trace.config.inversion.ConfigHelper;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The span naming settings, as set: the version of the span attribute schema, the peer service
 * defaults, overrides and mapping, the integration service names and the peer hostname.
 *
 * <p>The naming schema reads its settings once, when the instrumentation decorators initialize,
 * which a native image does at build time: those settings are build-time ones.
 */
@ConfigGroup
public abstract class NamingConfig {
  /** The key of the span naming settings, to load them from a config. */
  public static final ConfigGroupKey<NamingConfig> NAMING_CONFIG_DESC =
      NamingConfigDescriptor.INSTANCE;

  private static final Logger log = LoggerFactory.getLogger(NamingConfig.class);

  @ConfigKey(
      value = "DD_TRACE_SPAN_ATTRIBUTE_SCHEMA",
      lifecycle = BUILD_TIME,
      defaultMethod = "defaultSchemaVersion")
  abstract String configuredSchemaVersion();

  /**
   * Tells whether the peer service is computed by default with the v0 schema, as set. {@link
   * datadog.trace.api.Config#isPeerServiceDefaultsEnabled()} also disables it with the
   * OpenTelemetry semantics.
   *
   * @return whether the peer service defaults are enabled
   */
  @ConfigKey(value = "DD_TRACE_PEER_SERVICE_DEFAULTS_ENABLED", lifecycle = BUILD_TIME)
  public abstract boolean peerServiceDefaultsEnabled();

  @ConfigKey(
      value = "DD_TRACE_PEER_SERVICE_COMPONENT_OVERRIDES",
      lifecycle = BUILD_TIME,
      resolution = MERGE)
  @Nullable
  abstract Map<String, String> configuredPeerServiceComponentOverrides();

  @ConfigKey(value = "DD_TRACE_PEER_SERVICE_MAPPING", resolution = MERGE)
  @Nullable
  abstract Map<String, String> configuredPeerServiceMapping();

  /**
   * Tells whether the integrations stop setting their own service names with the v0 schema.
   *
   * @return whether the integration service names are removed
   */
  @ConfigKey(value = "DD_TRACE_REMOVE_INTEGRATION_SERVICE_NAMES_ENABLED", lifecycle = BUILD_TIME)
  public abstract boolean removeIntegrationServiceNamesEnabled();

  /**
   * Tells whether the hostname of the peer is tagged when its address is resolved.
   *
   * @return whether the peer hostname is enabled
   */
  @ConfigKey("DD_TRACE_PEER_HOSTNAME_ENABLED")
  public abstract boolean peerHostNameEnabled();

  /**
   * Returns the version of the span attribute schema, as set. {@link
   * datadog.trace.api.Config#getSpanAttributeSchemaVersion()} also forces {@code v0} with the
   * OpenTelemetry semantics. An invalid or out of range version logs a warning and gives {@code
   * v0}.
   *
   * @return the version, {@code 1} by default in Azure Functions, else {@code 0}
   */
  @Derived
  public int schemaVersion() {
    String version = configuredSchemaVersion();
    Matcher matcher = Pattern.compile("^v?(0|[1-9]\\d*)$").matcher(version);
    int parsedVersion = -1;
    if (matcher.matches()) {
      parsedVersion = Integer.parseInt(matcher.group(1));
    }
    if (parsedVersion < SCHEMA_MIN_VERSION || parsedVersion > SCHEMA_MAX_VERSION) {
      log.warn(
          "Invalid attribute schema version {} invalid or out of range [v{}, v{}]. Defaulting to v{}",
          version,
          SCHEMA_MIN_VERSION,
          SCHEMA_MAX_VERSION,
          SCHEMA_MIN_VERSION);
      parsedVersion = SCHEMA_MIN_VERSION;
    }
    return parsedVersion;
  }

  /**
   * Returns the peer service names of the spans per component, merged from every source.
   *
   * @return the unmodifiable peer service names, by component name
   */
  @Derived
  public Map<String, String> peerServiceComponentOverrides() {
    Map<String, String> overrides = configuredPeerServiceComponentOverrides();
    return overrides != null ? overrides : emptyMap();
  }

  /**
   * Returns the peer service names to rename, merged from every source.
   *
   * @return the unmodifiable new peer service names, by peer service name
   */
  @Derived
  public Map<String, String> peerServiceMapping() {
    Map<String, String> mapping = configuredPeerServiceMapping();
    return mapping != null ? mapping : emptyMap();
  }

  // Azure Functions use v1 so that their operation names match those of the other tracers
  static String defaultSchemaVersion() {
    boolean azureFunctions =
        ConfigHelper.env("FUNCTIONS_WORKER_RUNTIME") != null
            && ConfigHelper.env("FUNCTIONS_EXTENSION_VERSION") != null;
    return azureFunctions ? "v1" : "v" + SCHEMA_MIN_VERSION;
  }
}
