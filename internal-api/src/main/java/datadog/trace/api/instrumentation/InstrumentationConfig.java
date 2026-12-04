package datadog.trace.api.instrumentation;

import static datadog.config.Lifecycle.BUILD_TIME;
import static datadog.environment.JavaVirtualMachine.isJavaVersionAtLeast;
import static datadog.trace.api.Platform.isNativeImageBuilder;
import static datadog.trace.util.CollectionUtils.tryMakeImmutableList;
import static datadog.trace.util.CollectionUtils.tryMakeImmutableSet;
import static java.util.Collections.emptyList;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import datadog.config.ConfigKeyFamily;
import datadog.config.Derived;
import datadog.config.KeyFamily;
import datadog.trace.api.MethodFilterConfigParser;
import datadog.trace.api.ResolverCacheConfig;
import de.thetaphi.forbiddenapis.SuppressForbidden;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;

/**
 * The settings every integration shares, whatever the product: which integrations are enabled, the
 * methods to trace, the classes, class loaders and code sources to exclude or defer, the type
 * resolver caches and the context store mode. They decide what gets instrumented, so they are all
 * build-time: a native image keeps the values it was built with.
 */
@ConfigGroup(lifecycle = BUILD_TIME)
public abstract class InstrumentationConfig {
  /** The key of the instrumentation settings, to load them from a config. */
  public static final ConfigGroupKey<InstrumentationConfig> INSTRUMENTATION_CONFIG_DESC =
      InstrumentationConfigDescriptor.INSTANCE;

  /**
   * Returns the toggles of the integrations, {@code DD_TRACE_{name}_ENABLED}, each with its {@code
   * DD_TRACE_INTEGRATION_{name}_ENABLED} and {@code DD_INTEGRATION_{name}_ENABLED} aliases.
   *
   * @return the toggles
   */
  @ConfigKeyFamily("DD_TRACE_{name}_ENABLED")
  abstract KeyFamily<Boolean> integrationToggles();

  /**
   * Tells whether integrations are enabled by default.
   *
   * @return {@code true} if integrations are enabled unless their toggle disables them
   */
  @ConfigKey("DD_INTEGRATIONS_ENABLED")
  public abstract boolean integrationsEnabled();

  @ConfigKey("DD_TRACE_METHODS")
  @Nullable
  abstract String configuredTraceMethods();

  // TODO(CFG-2) Bind the lists below as List<String> and drop items() once the configuration
  // registry declares them as arrays instead of strings.
  @ConfigKey("DD_TRACE_CLASSES_EXCLUDE")
  @Nullable
  abstract String configuredExcludedClasses();

  /**
   * Returns the file that lists more classes to exclude from instrumentation.
   *
   * @return the path of the file, or {@code null} if none is configured
   */
  @ConfigKey("DD_TRACE_CLASSES_EXCLUDE_FILE")
  @Nullable
  public abstract String excludedClassesFile();

  @ConfigKey("DD_TRACE_CLASSLOADERS_EXCLUDE")
  @Nullable
  abstract String configuredExcludedClassLoaders();

  @ConfigKey("DD_TRACE_CODESOURCES_EXCLUDE")
  @Nullable
  abstract String configuredExcludedCodeSources();

  @ConfigKey("DD_TRACE_CLASSLOADERS_DEFER")
  @Nullable
  abstract String configuredDeferredClassLoaders();

  /**
   * Returns the delay before the deferred integrations are applied.
   *
   * @return the delay, as a duration such as {@code 10s}, or {@code null} if integrations are not
   *     deferred
   */
  @ConfigKey("DD_EXPERIMENTAL_DEFER_INTEGRATIONS_UNTIL")
  @Nullable
  public abstract String deferIntegrationsUntil();

  /**
   * Returns the preset of the type resolver caches.
   *
   * @return the preset
   */
  @ConfigKey("DD_RESOLVER_CACHE_CONFIG")
  public abstract ResolverCacheConfig resolverCacheConfig();

  /**
   * Returns the directory where the type resolver caches its results.
   *
   * @return the directory, or {@code null} if none is configured
   */
  @ConfigKey("DD_RESOLVER_CACHE_DIR")
  @Nullable
  public abstract String resolverCacheDir();

  /**
   * Tells whether the type resolver assumes that class names are unique across class loaders.
   *
   * @return {@code true} if class names are unique
   */
  @ConfigKey("DD_RESOLVER_NAMES_ARE_UNIQUE")
  public abstract boolean resolverNamesAreUnique();

  /**
   * Tells whether the type resolver builds a simple method graph. It does by default, except in the
   * native image builder, where the graph affects reachability analysis.
   *
   * @return {@code true} if the type resolver builds a simple method graph
   */
  @ConfigKey(value = "DD_RESOLVER_SIMPLE_METHOD_GRAPH", defaultMethod = "defaultSimpleMethodGraph")
  public abstract boolean resolverSimpleMethodGraph();

  /**
   * Tells whether the type resolver loads classes it cannot find as resources.
   *
   * @return {@code true} if the type resolver may load classes
   */
  @ConfigKey("DD_RESOLVER_USE_LOADCLASS")
  public abstract boolean resolverUseLoadClass();

  /**
   * Tells whether the type resolver uses the caches of URL connections.
   *
   * @return whether URL caches are used, or {@code null} to keep the JVM setting
   */
  @ConfigKey("DD_RESOLVER_USE_URL_CACHES")
  @Nullable
  public abstract Boolean resolverUseUrlCaches();

  @ConfigKey("DD_RESOLVER_RESET_INTERVAL")
  abstract int configuredResolverResetInterval();

  /**
   * Tells whether context stores inject fields into the classes they hold values for.
   *
   * @return {@code true} if field injection is enabled
   */
  @ConfigKey("DD_TRACE_RUNTIME_CONTEXT_FIELD_INJECTION")
  public abstract boolean runtimeContextFieldInjection();

  /**
   * Tells whether field injection also injects a {@code serialVersionUID} field, to keep the
   * serialization of classes it changes compatible.
   *
   * @return {@code true} if {@code serialVersionUID} fields are injected
   */
  @ConfigKey("DD_TRACE_SERIALVERSIONUID_FIELD_INJECTION")
  public abstract boolean serialVersionUIDFieldInjection();

  /**
   * Tells whether the legacy context manager, which requires a tracer, manages contexts.
   *
   * @return {@code true} if the legacy context manager is enabled
   */
  @ConfigKey("DD_LEGACY_CONTEXT_MANAGER_ENABLED")
  public abstract boolean legacyContextManagerEnabled();

  /**
   * Tells whether each context store keeps its own map. It does by default before Java 17, which
   * uses shared context storage.
   *
   * @return {@code true} if each context store keeps its own map
   */
  @ConfigKey(
      value = "DD_TRACE_RUNTIME_CONTEXT_MAP_PER_STORE",
      defaultMethod = "defaultContextMapPerStore")
  public abstract boolean runtimeContextMapPerStore();

  static boolean defaultSimpleMethodGraph() {
    return !isNativeImageBuilder();
  }

  static boolean defaultContextMapPerStore() {
    return !isJavaVersionAtLeast(17);
  }

  /**
   * Returns the methods to trace, by class name.
   *
   * @return the unmodifiable map of method names, {@code *} for all, by class name
   */
  @Derived
  public Map<String, Set<String>> traceMethods() {
    return MethodFilterConfigParser.parse(configuredTraceMethods());
  }

  /**
   * Returns the classes to exclude from instrumentation, each a class name or a prefix ending with
   * {@code *}.
   *
   * @return the unmodifiable list of excluded classes
   */
  @Derived
  public List<String> excludedClasses() {
    return items(configuredExcludedClasses());
  }

  /**
   * Returns the class names of the class loaders whose classes are not instrumented.
   *
   * @return the unmodifiable set of class names
   */
  @Derived
  public Set<String> excludedClassLoaders() {
    return tryMakeImmutableSet(items(configuredExcludedClassLoaders()));
  }

  /**
   * Returns the code sources whose classes are not instrumented.
   *
   * @return the unmodifiable list of code sources
   */
  @Derived
  public List<String> excludedCodeSources() {
    return items(configuredExcludedCodeSources());
  }

  /**
   * Returns the class names of the class loaders whose classes are instrumented once the deferred
   * integrations are applied.
   *
   * @return the unmodifiable set of class names
   */
  @Derived
  public Set<String> deferredClassLoaders() {
    return tryMakeImmutableSet(items(configuredDeferredClassLoaders()));
  }

  /**
   * Returns the interval between resets of the type resolver caches. The native image builder never
   * resets them.
   *
   * @return the interval, in seconds
   */
  @Derived
  public int resolverResetInterval() {
    return isNativeImageBuilder() ? 0 : configuredResolverResetInterval();
  }

  /**
   * Tells whether an integration is enabled from the toggles of its names. When it is enabled by
   * default, any name can disable it; else any name can enable it.
   *
   * @param names the names of the integration
   * @param defaultEnabled whether the integration is enabled when no toggle is set
   * @return {@code true} if the integration is enabled
   */
  public boolean integrationEnabled(Iterable<String> names, boolean defaultEnabled) {
    boolean anyEnabled = defaultEnabled;
    for (String name : names) {
      boolean enabled = integrationToggles().get(name, defaultEnabled);
      anyEnabled = defaultEnabled ? anyEnabled && enabled : anyEnabled || enabled;
    }
    return anyEnabled;
  }

  /**
   * Splits a comma-separated list, trimming each item and keeping empty ones.
   *
   * @param value the list, or {@code null}
   * @return the unmodifiable items, none if the list is blank
   */
  @SuppressForbidden // split on single-character uses a fast path
  private static List<String> items(@Nullable String value) {
    String trimmed = value == null ? "" : value.trim();
    if (trimmed.isEmpty()) {
      return emptyList();
    }
    String[] parts = trimmed.split(",", -1);
    List<String> items = new ArrayList<>(parts.length);
    for (String part : parts) {
      items.add(part.trim());
    }
    return tryMakeImmutableList(items);
  }
}
