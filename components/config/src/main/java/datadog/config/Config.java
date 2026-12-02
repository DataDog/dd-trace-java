package datadog.config;

import static datadog.config.Lifecycle.BUILD_TIME;
import static datadog.config.Lifecycle.RUNTIME;
import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;

import datadog.config.internal.ConfigInternals;
import datadog.config.internal.ConfigResolver;
import datadog.config.internal.FamilySpec;
import datadog.config.internal.GroupDescriptor;
import datadog.config.internal.KeySpec;
import datadog.config.source.ConfigSource;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javax.annotation.Nullable;

/**
 * Resolves configuration keys from a snapshot of sources and reports them to telemetry. Config
 * groups are loaded from it with their {@linkplain ConfigGroupKey key}: {@code
 * config.load(EXAMPLE_CONFIG_DESC)}. A config keeps the groups loaded from it: it returns the same
 * instance of a group on every load.
 *
 * <p>A config is opaque: code holding one can load groups from it, and nothing else. Startup code
 * builds it and passes groups, not the config, to the products.
 *
 * <p>A config has a phase, fixed when it is built:
 *
 * <ul>
 *   <li>a runtime config, the default, gives full groups. With {@linkplain
 *       Builder#frozenBuildTimeValues frozen values}, as at native image runtime, the build-time
 *       keys that the image build resolved keep the values the image was built with, and the other
 *       keys read the sources;
 *   <li>a {@linkplain Builder#buildTime() build-time} config, as in the native image builder, only
 *       reads build-time keys: the groups it gives throw on their runtime accessors.
 * </ul>
 *
 * <p>Each key is resolved and reported once per config, whatever the number of groups that bind it,
 * and every binding of a key must have the same {@linkplain Lifecycle lifecycle}. Configs are
 * thread-safe.
 */
public final class Config {
  static {
    ConfigInternals.install(new Internals());
  }

  private final ConfigResolver resolver;
  private final ConfigDiagnostics diagnostics;
  private final boolean buildTime;
  @Nullable private final Frozen frozen;

  /** The first binding resolved of each key, whose lifecycle every other binding must have. */
  private final ConcurrentHashMap<String, KeySpec<?>> bindings = new ConcurrentHashMap<>();

  /** The group created from this config by each descriptor. */
  private final ConcurrentHashMap<GroupDescriptor<?>, Object> groups = new ConcurrentHashMap<>();

  private Config(Builder builder) {
    this.resolver = new ConfigResolver(builder.sources, builder.reporter, builder.diagnostics);
    this.diagnostics = builder.diagnostics;
    this.buildTime = builder.buildTime;
    this.frozen = builder.frozen == null ? null : new Frozen(builder, builder.frozen);
  }

  /**
   * Starts a runtime config with no source, no telemetry and no diagnostics.
   *
   * @return a builder of a config
   */
  public static Builder builder() {
    return new Builder();
  }

  /**
   * Loads a group. The first load creates the group, and the next ones return the same instance.
   * Build-time and runtime configs are distinct, so each keeps its own group.
   *
   * @param key the key of the group, such as {@code EXAMPLE_CONFIG_DESC}
   * @param <G> the type of the group
   * @return the group created from this config
   * @throws IllegalArgumentException if the key is not the descriptor that the config annotation
   *     processor generates for the group
   */
  public <G> G load(ConfigGroupKey<G> key) {
    if (!(key instanceof GroupDescriptor)) {
      throw new IllegalArgumentException(
          key + " is not a config group key: use the key that the group declares");
    }
    return group((GroupDescriptor<G>) key);
  }

  @Nullable
  <T> T resolve(KeySpec<T> spec) {
    return lookup(spec, spec.defaultValue(), bind(spec));
  }

  @Nullable
  <T> T resolveMember(FamilySpec<T> family, String key, T fallback) {
    KeySpec<T> member = family.member(key);
    boolean declared = member != null;
    if (member == null) {
      member = family.undeclaredMember(key);
    }
    boolean first = bind(member);
    if (first && !declared) {
      this.diagnostics.undeclaredFamilyMember(family.pattern(), key);
    }
    return lookup(member, fallback, first);
  }

  /**
   * Records the binding of a key.
   *
   * @param spec the spec of the binding
   * @return whether it is the first binding of the key resolved by this config
   * @throws ConfigLifecycleException if the binding cannot be read by this config, or if the key
   *     has a binding of another lifecycle
   */
  private boolean bind(KeySpec<?> spec) {
    if (this.buildTime && spec.lifecycle() == RUNTIME) {
      throw ConfigInternals.runtimeKeyAtBuildTime(spec);
    }
    KeySpec<?> first = this.bindings.putIfAbsent(spec.name(), spec);
    if (first != null && first.lifecycle() != spec.lifecycle()) {
      throw new ConfigLifecycleException(
          spec.name()
              + " is bound as "
              + describe(first)
              + " and as "
              + describe(spec)
              + ". Declare the same lifecycle on every binding of a key.");
    }
    return first == null;
  }

  private static String describe(KeySpec<?> spec) {
    return spec.binding() == null
        ? spec.lifecycle().name()
        : spec.lifecycle() + " by " + spec.binding();
  }

  @Nullable
  private <T> T lookup(KeySpec<T> spec, @Nullable T defaultValue, boolean first) {
    Frozen frozen = this.frozen;
    if (frozen == null || spec.lifecycle() != BUILD_TIME || !frozen.names.contains(spec.name())) {
      // TODO Decide whether to report to diagnostics a build-time key that the image build did not
      //  resolve, which reads the live sources here instead of a value the image was built with.
      return this.resolver.resolve(spec, defaultValue);
    }
    T value = frozen.resolver.resolve(spec, defaultValue);
    if (first) {
      T live = frozen.live.resolve(spec, null);
      if (live != null && !live.equals(value)) {
        this.diagnostics.ignoredBuildTimeOverride(spec.name(), value, live, spec.sensitive());
      }
    }
    return value;
  }

  /**
   * Returns the group of a descriptor, created on first use. Without locking, groups created in a
   * race are all valid and only the first one stored is kept.
   *
   * @param descriptor the descriptor of the group
   * @param <G> the type of the group
   * @return the group created from this config
   */
  private <G> G group(GroupDescriptor<G> descriptor) {
    Object group = this.groups.get(descriptor);
    if (group == null) {
      G created = descriptor.create(this);
      group = this.groups.putIfAbsent(descriptor, created);
      if (group == null) {
        return created;
      }
    }
    return descriptor.groupType().cast(group);
  }

  private FrozenConfig freeze() {
    if (!this.buildTime) {
      throw new IllegalStateException("Only a build-time Config can be frozen");
    }
    List<KeySpec<?>> specs = new ArrayList<>(this.bindings.values());
    Set<String> names = new HashSet<>();
    for (KeySpec<?> spec : specs) {
      names.add(spec.name());
    }
    return new FrozenConfig(this.resolver.snapshot(specs), names);
  }

  /** Builds a {@link Config}. */
  public static final class Builder {
    private List<ConfigSource> sources = emptyList();
    private ConfigReporter reporter = ConfigReporter.NO_OP;
    private ConfigDiagnostics diagnostics = ConfigDiagnostics.NO_OP;
    private boolean buildTime;
    @Nullable private FrozenConfig frozen;

    private Builder() {}

    /**
     * Sets the sources, read as a snapshot: their order is their only precedence rule.
     *
     * @param sources the sources, highest precedence first
     * @return this builder
     */
    public Builder sources(ConfigSource... sources) {
      return sources(asList(sources));
    }

    /**
     * Sets the sources, read as a snapshot: their order is their only precedence rule.
     *
     * @param sources the sources, highest precedence first
     * @return this builder
     */
    public Builder sources(List<? extends ConfigSource> sources) {
      this.sources = new ArrayList<>(sources);
      return this;
    }

    /**
     * Sets the receiver of configuration telemetry.
     *
     * @param reporter the reporter
     * @return this builder
     */
    public Builder reporter(ConfigReporter reporter) {
      this.reporter = reporter;
      return this;
    }

    /**
     * Sets the receiver of configuration problems, such as invalid values.
     *
     * @param diagnostics the diagnostics
     * @return this builder
     */
    public Builder diagnostics(ConfigDiagnostics diagnostics) {
      this.diagnostics = diagnostics;
      return this;
    }

    /**
     * Makes the config a build-time one, for the native image builder and tests of build-time code:
     * it refuses to read runtime keys.
     *
     * @return this builder
     */
    public Builder buildTime() {
      this.buildTime = true;
      return this;
    }

    /**
     * Gives the build-time keys that a native image build resolved the values the image was built
     * with, for the image runtime. The other keys, runtime ones included, still read the sources.
     *
     * @param frozen the values frozen by the native image builder
     * @return this builder
     */
    public Builder frozenBuildTimeValues(FrozenConfig frozen) {
      this.frozen = frozen;
      return this;
    }

    /**
     * Builds the config.
     *
     * @return the config
     * @throws IllegalStateException if the config is a build-time one with frozen values
     */
    public Config build() {
      if (this.buildTime && this.frozen != null) {
        throw new IllegalStateException("A build-time Config cannot have frozen build-time values");
      }
      return new Config(this);
    }
  }

  /** The frozen build-time values of a runtime config. */
  private static final class Frozen {
    final Set<String> names;

    /** Resolves the frozen keys from their frozen values, with their build-time origins. */
    final ConfigResolver resolver;

    /** Resolves the frozen keys from the live sources, to report ignored values. */
    final ConfigResolver live;

    Frozen(Builder builder, FrozenConfig frozen) {
      this.names = frozen.names;
      this.resolver = new ConfigResolver(frozen.sources, builder.reporter, builder.diagnostics);
      this.live =
          new ConfigResolver(builder.sources, ConfigReporter.NO_OP, ConfigDiagnostics.NO_OP);
    }
  }

  /** The entry points of {@link ConfigInternals}. */
  private static final class Internals implements ConfigInternals.Access {
    @Nullable
    @Override
    public <T> T resolve(Config config, KeySpec<T> spec) {
      return config.resolve(spec);
    }

    @Override
    public <T> KeyFamily<T> family(Config config, FamilySpec<T> spec) {
      return new KeyFamily<>(config, spec);
    }

    @Override
    public boolean isBuildTime(Config config) {
      return config.buildTime;
    }

    @Override
    public FrozenConfig freeze(Config config) {
      return config.freeze();
    }
  }
}
