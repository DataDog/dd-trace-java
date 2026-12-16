package datadog.config;

import static java.util.Collections.unmodifiableList;
import static java.util.Collections.unmodifiableSet;

import datadog.config.source.ConfigSource;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The build-time values a native image is built with: the raw values that each source gave the
 * build-time keys a build-time {@link Config} resolved, with their origins and configuration ids.
 * It holds no reference to the sources themselves, so the native image builder can store it in the
 * image heap.
 *
 * <p>The native image builder gets it from {@link datadog.config.internal.ConfigInternals#freeze},
 * and the image runtime passes it to {@link Config.Builder#frozenBuildTimeValues}. Immutable.
 */
public final class FrozenConfig {
  /** The raw values of the frozen keys, one source per build-time source, highest first. */
  final List<ConfigSource> sources;

  /** The frozen keys, including those no source set. */
  final Set<String> names;

  FrozenConfig(List<ConfigSource> sources, Set<String> names) {
    this.sources = unmodifiableList(new ArrayList<>(sources));
    this.names = unmodifiableSet(new HashSet<>(names));
  }
}
