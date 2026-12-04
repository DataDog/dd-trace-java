package datadog.config;

import datadog.config.internal.ConfigInternals;
import datadog.config.source.ConfigSource;
import java.util.List;
import java.util.Set;

/**
 * The build-time values a native image is built with: the raw values that each source of a
 * build-time {@link Config} gave the build-time keys it resolved, with their origins and
 * configuration ids.
 *
 * <p>It is a view that follows the keys the build-time config resolves after the freeze, so the
 * native image builder freezes its config when it starts and still gets every build-time key that
 * the image build resolves. It holds no reference to the config nor to its sources, so the builder
 * can store it in the image heap. Its API cannot change it, and nothing changes it once the image
 * is built.
 *
 * <p>The native image builder gets it from {@link ConfigInternals#freeze}, and the image runtime
 * passes it to {@link Config.Builder#frozenBuildTimeValues}.
 */
public final class FrozenConfig {
  /**
   * The raw values of the frozen keys, one unmodifiable view per build-time source, highest first.
   */
  final List<ConfigSource> sources;

  /** The unmodifiable view of the frozen keys, including those no source set. */
  final Set<String> names;

  FrozenConfig(List<ConfigSource> sources, Set<String> names) {
    this.sources = sources;
    this.names = names;
  }
}
