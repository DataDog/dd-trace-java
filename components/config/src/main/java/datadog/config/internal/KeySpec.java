package datadog.config.internal;

import static datadog.config.Resolution.FIRST;
import static datadog.config.Resolution.MERGE;

import datadog.config.Resolution;
import javax.annotation.Nullable;

/**
 * What resolving one key needs: its declaration name and aliases, its sensitivity, its default, its
 * conversion and its resolution mode. Specs are immutable.
 *
 * <p>Specs that share a declaration name describe the same declared key, so they must have the same
 * aliases, sensitivity, conversion and resolution mode. Their defaults may differ: key families
 * resolve their members with the caller's fallback.
 *
 * @param <T> the type of the value of the key
 */
public final class KeySpec<T> {
  private final String name;
  private static final String[] NO_ALIASES = {};

  private final String[] aliases;
  private final boolean sensitive;
  @Nullable private final T defaultValue;
  private final Conversion<T> conversion;
  private final Resolution resolution;

  private KeySpec(Builder<T> builder) {
    this.name = builder.name;
    this.aliases = builder.aliases;
    this.sensitive = builder.sensitive;
    this.defaultValue = builder.defaultValue;
    this.conversion = builder.conversion;
    this.resolution = builder.resolution;
  }

  /**
   * Starts the spec of a key, with no alias, not sensitive, a {@code null} default and the {@link
   * Resolution#FIRST} resolution mode.
   *
   * @param name the declaration name of the key
   * @param conversion the conversion of the raw values of the key
   * @param <T> the type of the value of the key
   * @return a builder of the spec
   */
  public static <T> Builder<T> builder(String name, Conversion<T> conversion) {
    return new Builder<>(name, conversion);
  }

  /**
   * Returns the declaration name of the key.
   *
   * @return the declaration name, in environment variable form
   */
  public String name() {
    return this.name;
  }

  /**
   * Returns the aliases of the key, looked up in each source after the declaration name.
   *
   * @return the aliases, in lookup order, not to be modified
   */
  public String[] aliases() {
    return this.aliases;
  }

  /**
   * Tells whether the value of the key must be redacted in telemetry and diagnostics.
   *
   * @return whether the key is sensitive
   */
  public boolean sensitive() {
    return this.sensitive;
  }

  /**
   * Returns the declared default of the key.
   *
   * @return the declared default, or {@code null} if the key has none
   */
  @Nullable
  public T defaultValue() {
    return this.defaultValue;
  }

  /**
   * Returns the conversion of the raw values of the key.
   *
   * @return the conversion
   */
  public Conversion<T> conversion() {
    return this.conversion;
  }

  /**
   * Returns how the value of the key is picked from the sources.
   *
   * @return the resolution mode
   */
  public Resolution resolution() {
    return this.resolution;
  }

  /**
   * Builds a {@link KeySpec}.
   *
   * @param <T> the type of the value of the key
   */
  public static final class Builder<T> {
    private final String name;
    private final Conversion<T> conversion;
    private String[] aliases = NO_ALIASES;
    private boolean sensitive;
    @Nullable private T defaultValue;
    private Resolution resolution = FIRST;

    private Builder(String name, Conversion<T> conversion) {
      this.name = name;
      this.conversion = conversion;
    }

    /**
     * Sets the aliases of the key.
     *
     * @param aliases the aliases, in lookup order
     * @return this builder
     */
    public Builder<T> aliases(String... aliases) {
      this.aliases = aliases;
      return this;
    }

    /**
     * Sets whether the value of the key must be redacted in telemetry and diagnostics.
     *
     * @param sensitive {@code true} if sensitive, {@code false} otherwise
     * @return this builder
     */
    public Builder<T> sensitive(boolean sensitive) {
      this.sensitive = sensitive;
      return this;
    }

    /**
     * Sets the declared default of the key.
     *
     * @param defaultValue the declared default, or {@code null} for none
     * @return this builder
     */
    public Builder<T> defaultValue(@Nullable T defaultValue) {
      this.defaultValue = defaultValue;
      return this;
    }

    /**
     * Sets how the value of the key is picked from the sources.
     *
     * @param resolution the resolution mode
     * @return this builder
     */
    public Builder<T> resolution(Resolution resolution) {
      this.resolution = resolution;
      return this;
    }

    /**
     * Builds the spec.
     *
     * @return the spec
     * @throws IllegalStateException if the resolution mode is {@link Resolution#MERGE} and the
     *     conversion is not to a map
     */
    public KeySpec<T> build() {
      if (this.resolution == MERGE && this.conversion.mapFormat() == null) {
        throw new IllegalStateException(
            "Key " + this.name + " cannot be merged: its conversion is not to a map");
      }
      return new KeySpec<>(this);
    }
  }
}
