package datadog.config;

import datadog.config.internal.FamilySpec;
import datadog.config.internal.PropertyNames;

/**
 * Keys resolved by name at runtime, whose names follow one pattern, such as {@code
 * DD_{name}_ENABLED}. A config group binds a family with {@code @ConfigKeyFamily}.
 *
 * <p>A family caches nothing: its {@link Config} resolves and reports each key once. Lookups are
 * for setup code; code that needs a value on every call keeps it.
 *
 * @param <T> the type of the values of the keys
 */
public final class KeyFamily<T> {
  private final Config config;
  private final FamilySpec<T> spec;

  KeyFamily(Config config, FamilySpec<T> spec) {
    this.config = config;
    this.spec = spec;
  }

  /**
   * Returns the value of the key of a name. The name is normalized: separators ({@code .}, {@code
   * -}) read as {@code _} and case does not matter, so {@code some.name} reads {@code
   * DD_SOME_NAME_ENABLED}. The key is resolved with its declared aliases.
   *
   * <p>The fallback replaces the declared default of the key, for this call only: a key that no
   * source sets reads as the fallback, and so does a set but invalid value wherever the rule of its
   * type reads the default.
   *
   * @param name the name, such as {@code some-name}
   * @param fallback the value when no source gives one
   * @return the value of the key, or the fallback
   * @throws ConfigLifecycleException if the family is a runtime one and the config is a build-time
   *     one, or if the key is bound elsewhere with another lifecycle
   */
  public T get(String name, T fallback) {
    return this.config.resolveMember(
        this.spec, this.spec.key(PropertyNames.normalize(name)), fallback);
  }
}
