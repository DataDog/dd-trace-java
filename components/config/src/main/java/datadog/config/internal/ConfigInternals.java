package datadog.config.internal;

import datadog.config.Config;
import datadog.config.ConfigLifecycleException;
import datadog.config.FrozenConfig;
import datadog.config.KeyFamily;
import javax.annotation.Nullable;

/**
 * Resolution entry points for generated config group code and the native image hook. A {@link
 * Config} is opaque: these are the only ways to read keys from it.
 */
public final class ConfigInternals {
  // Set while Config initializes: code that holds a Config sees it, as class initialization
  // happens before any use of the class.
  private static Access access;

  private ConfigInternals() {}

  /**
   * Resolves a key. Each key is resolved and reported to telemetry once per config, whatever the
   * number of specs that bind it. A config with frozen build-time values gives build-time keys the
   * value the image was built with.
   *
   * @param config the config
   * @param spec the spec of the key
   * @param <T> the type of the value of the key
   * @return the value of the key, or its declared default if no source gives one
   * @throws ConfigLifecycleException if the key is a runtime one and the config is a build-time
   *     one, or if the key was resolved with another lifecycle
   */
  @Nullable
  public static <T> T resolve(Config config, KeySpec<T> spec) {
    return access.resolve(config, spec);
  }

  /**
   * Returns a key family. Its lookups resolve keys as {@link #resolve} does.
   *
   * @param config the config
   * @param spec the spec of the family
   * @param <T> the type of the values of the keys
   * @return the family
   */
  public static <T> KeyFamily<T> family(Config config, FamilySpec<T> spec) {
    return access.family(config, spec);
  }

  /**
   * Tells whether a config is a build-time one, as the native image builder uses. Group descriptors
   * create their build-time implementation from it.
   *
   * @param config the config
   * @return whether the config is a build-time one
   */
  public static boolean isBuildTime(Config config) {
    return access.isBuildTime(config);
  }

  /**
   * Freezes the build-time keys a build-time config resolves, for the native image builder to store
   * in the image heap. The frozen values follow the keys the config resolves after this call, so
   * the builder freezes its config once, when it starts.
   *
   * @param config the build-time config
   * @return the frozen values
   * @throws IllegalStateException if the config is not a build-time one
   */
  public static FrozenConfig freeze(Config config) {
    return access.freeze(config);
  }

  /**
   * Returns the error of a runtime key read from build-time code. The build-time implementation of
   * a group throws it from the accessors of its runtime keys.
   *
   * @param spec the spec of the runtime key
   * @return the error, which names the binding and the key and gives both fixes
   */
  public static ConfigLifecycleException runtimeKeyAtBuildTime(KeySpec<?> spec) {
    String fixes = ". Either declare it BUILD_TIME, or read it at runtime instead.";
    return new ConfigLifecycleException(
        spec.binding() == null
            ? spec.name() + " is a runtime setting, read from build-time code" + fixes
            : spec.binding()
                + " reads "
                + spec.name()
                + ", a runtime setting, from build-time code"
                + fixes);
  }

  /**
   * Describes a group, as the {@code toString()} of its generated implementations does: its keys
   * and their values, sensitive values masked.
   *
   * @param group the simple name of the group
   * @param specsAndValues the spec of each key, of type {@link KeySpec}, each followed by its value
   * @return the description, such as {@code ExampleConfig{DD_EXAMPLE_ENABLED=true}}
   */
  public static String describe(String group, @Nullable Object... specsAndValues) {
    StringBuilder description = new StringBuilder(group).append('{');
    for (int i = 0; i < specsAndValues.length; i += 2) {
      KeySpec<?> spec = (KeySpec<?>) specsAndValues[i];
      Object value = specsAndValues[i + 1];
      description.append(i == 0 ? "" : ", ").append(spec.name()).append('=');
      description.append(spec.sensitive() && value != null ? "****" : value);
    }
    return description.append('}').toString();
  }

  /**
   * Installs the implementation of these entry points.
   *
   * @param access the implementation, which {@link Config} installs when its class initializes
   * @throws IllegalStateException if an implementation is already installed
   */
  public static void install(Access access) {
    if (ConfigInternals.access != null) {
      throw new IllegalStateException("Config internals are already installed");
    }
    ConfigInternals.access = access;
  }

  /** The implementation of the entry points, which only {@link Config} provides. */
  public interface Access {
    /**
     * Resolves a key.
     *
     * @param config the config
     * @param spec the spec of the key
     * @param <T> the type of the value of the key
     * @return the value of the key, or its declared default
     */
    @Nullable
    <T> T resolve(Config config, KeySpec<T> spec);

    /**
     * Returns a key family.
     *
     * @param config the config
     * @param spec the spec of the family
     * @param <T> the type of the values of the keys
     * @return the family
     */
    <T> KeyFamily<T> family(Config config, FamilySpec<T> spec);

    /**
     * Tells whether a config is a build-time one.
     *
     * @param config the config
     * @return whether the config is a build-time one
     */
    boolean isBuildTime(Config config);

    /**
     * Freezes the build-time keys a build-time config resolves, now and later.
     *
     * @param config the build-time config
     * @return the frozen values
     */
    FrozenConfig freeze(Config config);
  }
}
