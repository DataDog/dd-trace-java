package datadog.trace.api.tracer;

import static datadog.config.Lifecycle.BUILD_TIME;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import datadog.config.Derived;
import javax.annotation.Nullable;

/**
 * The internal settings of the tracer: the scopes, the clock synchronization, the span builders,
 * the tag stores and caches, the git metadata, the service discovery and the tracer resolver.
 */
@ConfigGroup
public abstract class TracerInternalsConfig {
  /** The key of the tracer internal settings, to load them from a config. */
  public static final ConfigGroupKey<TracerInternalsConfig> TRACER_INTERNALS_CONFIG_DESC =
      TracerInternalsConfigDescriptor.INSTANCE;

  /**
   * Returns the maximum depth of the scope stack of a thread.
   *
   * @return the depth limit, or {@code 0} for no limit
   */
  @ConfigKey("DD_TRACE_SCOPE_DEPTH_LIMIT")
  public abstract int scopeDepthLimit();

  /**
   * Tells whether closing a scope that is not the active one fails.
   *
   * @return whether the scope strict mode is enabled
   */
  @ConfigKey("DD_TRACE_SCOPE_STRICT_MODE")
  public abstract boolean scopeStrictMode();

  /**
   * Returns how long an iteration scope without a surrounding scope stays active.
   *
   * @return the keep alive, in seconds, or {@code 0} for no background cleanup
   */
  @ConfigKey(value = "DD_TRACE_SCOPE_ITERATION_KEEP_ALIVE", lifecycle = BUILD_TIME)
  public abstract int scopeIterationKeepAlive();

  /**
   * Returns the period of the synchronization of the tracer clock with the system clock.
   *
   * @return the period, in seconds
   */
  @ConfigKey("DD_TRACE_CLOCK_SYNC_PERIOD")
  public abstract int clockSyncPeriod();

  /**
   * Tells whether the OpenTracing tracer resolver provides the Datadog tracer.
   *
   * @return whether the tracer resolver is enabled
   */
  @ConfigKey("DD_TRACE_RESOLVER_ENABLED")
  public abstract boolean resolverEnabled();

  /**
   * Tells whether the tags set on a span builder take precedence over the tags the tracer adds.
   *
   * @return whether the builder tags take precedence
   */
  @ConfigKey("DD_TRACE_BUILDER_TAGS_PRECEDENCE_ENABLED")
  public abstract boolean builderTagsPrecedenceEnabled();

  /**
   * Tells whether the single span builders are reused per thread.
   *
   * @return whether the span builder reuse is enabled
   */
  @ConfigKey(value = "DD_SPAN_BUILDER_REUSE_ENABLED", lifecycle = BUILD_TIME)
  public abstract boolean spanBuilderReuseEnabled();

  /**
   * Tells whether the tags are kept in the dense store. The tag map picks its store once, when it
   * initializes, which a native image may do at build time: the setting is a build-time one.
   *
   * @return whether the dense tag store is enabled
   */
  @ConfigKey(value = "DD_TRACE_EXPERIMENTAL_DENSE_TAGS_ENABLED", lifecycle = BUILD_TIME)
  public abstract boolean denseTagsEnabled();

  @ConfigKey(value = "DD_TAG_NAME_UTF8_CACHE_SIZE", lifecycle = BUILD_TIME)
  abstract int configuredTagNameUtf8CacheSize();

  @ConfigKey(value = "DD_TAG_VALUE_UTF8_CACHE_SIZE", lifecycle = BUILD_TIME)
  abstract int configuredTagValueUtf8CacheSize();

  /**
   * Tells whether the git repository and commit are added to the traces and profiles.
   *
   * @return whether the git metadata is enabled
   */
  @ConfigKey("DD_TRACE_GIT_METADATA_ENABLED")
  public abstract boolean gitMetadataEnabled();

  /**
   * Tells whether the service discovery is enabled, as set. {@link
   * datadog.trace.api.Config#isServiceDiscoveryEnabled()} also defaults it from the CI Visibility
   * agentless mode.
   *
   * @return whether the service discovery is enabled, or {@code null} if unset
   */
  // TODO(CFG-3) Declare no default in the registry: the service discovery follows the CI
  //  Visibility agentless mode. Until then, the key defaults to unset and telemetry reports a null
  //  default.
  @ConfigKey(value = "DD_TRACE_SERVICE_DISCOVERY_ENABLED", defaultMethod = "unsetBoolean")
  @Nullable
  public abstract Boolean configuredServiceDiscoveryEnabled();

  /**
   * Returns the number of tag names whose UTF-8 encoding is cached.
   *
   * @return the cache size, {@code 0} if negative, which disables the cache
   */
  @Derived
  public int tagNameUtf8CacheSize() {
    return Math.max(configuredTagNameUtf8CacheSize(), 0);
  }

  /**
   * Returns the number of tag values whose UTF-8 encoding is cached.
   *
   * @return the cache size, {@code 0} if negative, which disables the cache
   */
  @Derived
  public int tagValueUtf8CacheSize() {
    return Math.max(configuredTagValueUtf8CacheSize(), 0);
  }

  @Nullable
  static Boolean unsetBoolean() {
    return null;
  }
}
