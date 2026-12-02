package datadog.config.internal;

import datadog.config.Config;
import datadog.config.ConfigGroupKey;
import datadog.config.Lifecycle;
import java.util.List;

/**
 * The descriptor of a config group: the key that the group declares, which creates the group for
 * {@link Config#load}, and the specs of its bindings, readable without loading an implementation.
 *
 * <p>The config annotation processor writes three package-private final classes per group, next to
 * it. Their shape is the contract between the processor and this component:
 *
 * <ul>
 *   <li>{@code <Group>Descriptor} implements this interface and is exposed as {@code INSTANCE}. It
 *       holds one {@code static final} {@link KeySpec} per {@code @ConfigKey} binding and one
 *       {@link FamilySpec} per {@code @ConfigKeyFamily} binding, with the declared name, aliases,
 *       sensitivity, default and conversion, the resolution mode, the lifecycle of the binding (its
 *       own, else the group's) and the binding name {@code <Group>.<accessor>()}.
 *   <li>{@code <Group>Impl}, the runtime implementation, has one {@code private final} field per
 *       key, family and derived value, and accessors that return them. Its constructor resolves
 *       every key with {@link ConfigInternals#resolve} and every family with {@link
 *       ConfigInternals#family}. In a group with derived values, it creates a private nested
 *       staging subclass of the group instead, which resolves them into fields that its accessors
 *       return, and memoizes derived values. The constructor then copies the keys and families, and
 *       calls each derived method of the staging in declaration order.
 *   <li>{@code <Group>BuildTimeImpl}, created from build-time configs only, has fields for its
 *       build-time keys and for every family, whose lookups refuse runtime keys. Its runtime key
 *       accessors throw {@link ConfigInternals#runtimeKeyAtBuildTime}. Its derived methods are
 *       {@code synchronized} and memoized, so they are computed on first access, and a derived
 *       value that reads a runtime key throws only when it is read.
 * </ul>
 *
 * <p>Both implementations have a package-private constructor that takes the {@link Config}. They
 * memoize each derived method {@code name()} in a value field and a {@code boolean} flag: the
 * override calls {@code super.name()} once, throws a {@link NullPointerException} if the result is
 * {@code null} and the method is not annotated {@code @Nullable}, and keeps the result only if the
 * call returns. Both implementations override {@code toString()} with {@link
 * ConfigInternals#describe}.
 *
 * @param <G> the type of the group
 */
public interface GroupDescriptor<G> extends ConfigGroupKey<G> {
  /**
   * Creates a new group, which {@link Config#load} keeps in the config.
   *
   * @param config the config to resolve the keys from
   * @return the build-time implementation if {@link ConfigInternals#isBuildTime} says the config is
   *     a build-time one, else the runtime implementation
   */
  G create(Config config);

  /**
   * Returns the type of the group.
   *
   * @return the abstract group class
   */
  Class<G> groupType();

  /**
   * Returns the lifecycle of the group, which its bindings without a lifecycle of their own have.
   *
   * @return the lifecycle of the group
   */
  Lifecycle lifecycle();

  /**
   * Returns the specs of the keys the group binds.
   *
   * @return the unmodifiable specs, in declaration order
   */
  List<KeySpec<?>> keys();

  /**
   * Returns the specs of the key families the group binds.
   *
   * @return the unmodifiable specs, in declaration order
   */
  List<FamilySpec<?>> families();

  /**
   * Reads every derived value of a group, which a build-time group computes on first access, so
   * that a derived value that cannot be computed throws.
   *
   * @param group a group created by this descriptor
   */
  void readDerivedValues(G group);
}
