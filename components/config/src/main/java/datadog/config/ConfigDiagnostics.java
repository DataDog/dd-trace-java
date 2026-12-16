package datadog.config;

import javax.annotation.Nullable;

/** Receives the configuration problems found by sources and resolution, as typed events. */
public interface ConfigDiagnostics {
  /** Diagnostics that ignore every event. */
  ConfigDiagnostics NO_OP = new ConfigDiagnostics() {};

  /**
   * Reports a raw value that does not convert to the type of its key. Resolution skips it: the key
   * reads the next valid value of a lower-precedence source, else its default, or, if it merges
   * maps, reads without the entries of that value.
   *
   * @param name the declaration name of the key
   * @param value the raw value
   * @param origin the origin of the source that set the value
   * @param cause the conversion failure, or {@code null} if the conversion did not throw
   * @param sensitive {@code true} if sensitive, {@code false} otherwise
   */
  default void invalidValue(
      String name,
      String value,
      ConfigOrigin origin,
      @Nullable Throwable cause,
      boolean sensitive) {}

  /**
   * Reports two property names of one source that normalize to the same declaration name.
   *
   * @param name the declaration name both property names normalize to
   * @param origin the origin of the source
   * @param usedProperty the property name whose value the source provides, the first in
   *     lexicographic order
   * @param ignoredProperty the property name whose value the source ignores
   */
  default void ambiguousSpelling(
      String name, ConfigOrigin origin, String usedProperty, String ignoredProperty) {}

  /**
   * Reports a key read through a key family but missing from its declared members. The key is still
   * resolved, without aliases.
   *
   * @param pattern the pattern of the family, such as {@code DD_{name}_ENABLED}
   * @param name the key, such as {@code DD_UNKNOWN_ENABLED}
   */
  default void undeclaredFamilyMember(String pattern, String name) {}

  /**
   * Reports a build-time key that the live sources of a native image set to another value than the
   * one the image was built with. The image keeps the value it was built with.
   *
   * @param name the declaration name of the key
   * @param frozenValue the value the image was built with, and still uses
   * @param liveValue the value the live sources give, ignored
   * @param sensitive {@code true} if sensitive, {@code false} otherwise
   */
  default void ignoredBuildTimeOverride(
      String name, @Nullable Object frozenValue, Object liveValue, boolean sensitive) {}
}
