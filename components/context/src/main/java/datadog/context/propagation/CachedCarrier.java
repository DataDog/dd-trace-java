package datadog.context.propagation;

import javax.annotation.Nullable;

/**
 * Read-only indexed view over an already-buffered carrier for zero-copy replay across propagators.
 */
public interface CachedCarrier {
  /**
   * Returns the number of buffered key-value pairs.
   *
   * @return the number of key-value pairs.
   */
  int pairCount();

  /**
   * Returns the key at the given pair index.
   *
   * @param index the pair index, from {@code 0} (inclusive) to {@link #pairCount()} (exclusive).
   * @return the key at {@code index}.
   */
  @Nullable
  String key(int index);

  /**
   * Returns the value at the given pair index.
   *
   * @param index the pair index, from {@code 0} (inclusive) to {@link #pairCount()} (exclusive).
   * @return the value at {@code index}.
   */
  @Nullable
  String value(int index);
}
