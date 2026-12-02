package datadog.config.internal;

import static datadog.config.Lifecycle.RUNTIME;
import static java.util.Collections.unmodifiableCollection;

import datadog.config.Lifecycle;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;

/**
 * What resolving the keys of a key family needs: the pattern of their names, the declared members
 * with their aliases and sensitivity, their conversion and the lifecycle of the family. Specs are
 * immutable.
 *
 * <p>Members have no default: a family resolves them with the fallback of each lookup.
 *
 * @param <T> the type of the values of the keys
 */
public final class FamilySpec<T> {
  private static final String NAME = "{name}";

  private final String pattern;
  private final String prefix;
  private final String suffix;
  private final Conversion<T> conversion;
  private final Lifecycle lifecycle;
  @Nullable private final String binding;
  private final Map<String, KeySpec<T>> members;

  private FamilySpec(Builder<T> builder) {
    this.pattern = builder.pattern;
    this.prefix = builder.prefix;
    this.suffix = builder.suffix;
    this.conversion = builder.conversion;
    this.lifecycle = builder.lifecycle;
    this.binding = builder.binding;
    this.members = new LinkedHashMap<>();
    for (Map.Entry<String, String[]> member : builder.members.entrySet()) {
      String key = member.getKey();
      this.members.put(
          key,
          spec(key)
              .aliases(member.getValue())
              .sensitive(builder.sensitiveMembers.contains(key))
              .build());
    }
  }

  /**
   * Starts the spec of a family, with no member, the {@link Lifecycle#RUNTIME} lifecycle and no
   * binding.
   *
   * @param pattern the pattern of the names of the keys, where {@code {name}} stands for the name
   *     of a member, such as {@code DD_{name}_ENABLED}
   * @param conversion the conversion of the raw values of the keys
   * @param <T> the type of the values of the keys
   * @return a builder of the spec
   * @throws IllegalArgumentException if the pattern does not hold {@code {name}} exactly once
   */
  public static <T> Builder<T> builder(String pattern, Conversion<T> conversion) {
    return new Builder<>(pattern, conversion);
  }

  /**
   * Returns the pattern of the names of the keys.
   *
   * @return the pattern, such as {@code DD_{name}_ENABLED}
   */
  public String pattern() {
    return this.pattern;
  }

  /**
   * Returns when the keys read through the family may be read.
   *
   * @return the lifecycle of the family
   */
  public Lifecycle lifecycle() {
    return this.lifecycle;
  }

  /**
   * Returns the accessor that binds the family, named in lifecycle errors.
   *
   * @return the binding, such as {@code InstrumentationConfig.integrationToggles()}, or {@code
   *     null} if it has none
   */
  @Nullable
  public String binding() {
    return this.binding;
  }

  /**
   * Returns the specs of the declared members.
   *
   * @return the unmodifiable specs, in declaration order
   */
  public Collection<KeySpec<T>> members() {
    return unmodifiableCollection(this.members.values());
  }

  /**
   * Returns the key of a member name.
   *
   * @param name the member name, in environment variable form, such as {@code SOME_NAME}
   * @return the key, such as {@code DD_SOME_NAME_ENABLED}
   */
  public String key(String name) {
    return this.prefix + name + this.suffix;
  }

  /**
   * Returns the spec of a declared member.
   *
   * @param key the key of the member, such as {@code DD_SOME_NAME_ENABLED}
   * @return the spec of the member, or {@code null} if the key is not declared
   */
  @Nullable
  public KeySpec<T> member(String key) {
    return this.members.get(key);
  }

  /**
   * Returns the spec of a key missing from the declared members: no alias, not sensitive, and the
   * conversion, lifecycle and binding of the family.
   *
   * @param key the key, such as {@code DD_UNKNOWN_ENABLED}
   * @return the spec of the key
   */
  public KeySpec<T> undeclaredMember(String key) {
    return spec(key).build();
  }

  private KeySpec.Builder<T> spec(String key) {
    return KeySpec.builder(key, this.conversion).lifecycle(this.lifecycle).binding(this.binding);
  }

  /**
   * Builds a {@link FamilySpec}.
   *
   * @param <T> the type of the values of the keys
   */
  public static final class Builder<T> {
    private final String pattern;
    private final String prefix;
    private final String suffix;
    private final Conversion<T> conversion;
    private final Map<String, String[]> members = new LinkedHashMap<>();
    private final Set<String> sensitiveMembers = new HashSet<>();
    private Lifecycle lifecycle = RUNTIME;
    @Nullable private String binding;

    private Builder(String pattern, Conversion<T> conversion) {
      int start = pattern.indexOf(NAME);
      if (start < 0 || start != pattern.lastIndexOf(NAME)) {
        throw new IllegalArgumentException(
            "Family pattern " + pattern + " must hold " + NAME + " exactly once");
      }
      this.pattern = pattern;
      this.prefix = pattern.substring(0, start);
      this.suffix = pattern.substring(start + NAME.length());
      this.conversion = conversion;
    }

    /**
     * Declares a member that is not sensitive.
     *
     * @param key the key of the member, such as {@code DD_SOME_NAME_ENABLED}
     * @param aliases the aliases of the key, in lookup order
     * @return this builder
     * @throws IllegalArgumentException if the key does not match the pattern
     */
    public Builder<T> member(String key, String... aliases) {
      return member(key, false, aliases);
    }

    /**
     * Declares a member.
     *
     * @param key the key of the member, such as {@code DD_SOME_NAME_ENABLED}
     * @param sensitive {@code true} if sensitive, {@code false} otherwise
     * @param aliases the aliases of the key, in lookup order
     * @return this builder
     * @throws IllegalArgumentException if the key does not match the pattern
     */
    public Builder<T> member(String key, boolean sensitive, String... aliases) {
      if (key.length() <= this.prefix.length() + this.suffix.length()
          || !key.startsWith(this.prefix)
          || !key.endsWith(this.suffix)) {
        throw new IllegalArgumentException(key + " does not match " + this.pattern);
      }
      this.members.put(key, aliases.clone());
      if (sensitive) {
        this.sensitiveMembers.add(key);
      } else {
        this.sensitiveMembers.remove(key);
      }
      return this;
    }

    /**
     * Sets when the keys read through the family may be read.
     *
     * @param lifecycle the lifecycle of the family
     * @return this builder
     */
    public Builder<T> lifecycle(Lifecycle lifecycle) {
      this.lifecycle = lifecycle;
      return this;
    }

    /**
     * Sets the accessor that binds the family, named in lifecycle errors.
     *
     * @param binding the binding, such as {@code InstrumentationConfig.integrationToggles()}
     * @return this builder
     */
    public Builder<T> binding(String binding) {
      this.binding = binding;
      return this;
    }

    /**
     * Builds the spec.
     *
     * @return the spec
     */
    public FamilySpec<T> build() {
      return new FamilySpec<>(this);
    }
  }
}
