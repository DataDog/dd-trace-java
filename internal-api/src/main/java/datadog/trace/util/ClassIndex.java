package datadog.trace.util;

import java.lang.reflect.Array;
import java.util.function.Function;
import java.util.function.ToIntFunction;

/**
 * Flat open-addressed set of classes, built once: {@link StringIndex} for {@code Class} keys.
 *
 * <p>Classes are hashed by name and matched by identity ({@code ==}). Identity is what {@code
 * Class.equals} means anyway, so nothing is lost, and lookups make no {@code equals} or {@code
 * hashCode} calls. Hashing by name, rather than by identity hash, never writes the object header
 * (which on JDK 8 would revoke biased locking for that class object) and is cached once the name
 * has been read.
 *
 * <p>A lookup can't match a different class with the same name, such as the same class file defined
 * by another loader: it may only miss.
 *
 * <p><b>Holds its classes strongly.</b> Use it for classes that never unload: JDK, bootstrap and
 * agent classes. For classes from application loaders, use {@link WeakClassIndex}.
 *
 * <p>Like {@link StringIndex}, consumers attach their own parallel payload arrays sized to {@link
 * #numSlots()} and indexed by the slot {@link #indexOf} returns.
 */
public final class ClassIndex {
  private final int[] hashes;
  private final Class<?>[] classes;

  private ClassIndex(int[] hashes, Class<?>[] classes) {
    this.hashes = hashes;
    this.classes = classes;
  }

  /** Builds an index of {@code classes}; duplicates are kept once. */
  public static ClassIndex of(Class<?>... classes) {
    int size = StringIndex.EmbeddingSupport.capacityFor(classes.length);
    int[] hashes = new int[size];
    Class<?>[] placed = new Class<?>[size];
    for (Class<?> type : classes) {
      put(hashes, placed, type, hash(type));
    }
    return new ClassIndex(hashes, placed);
  }

  /** The hash used for {@code type}: its name's, as {@link StringIndex} hashes it; never 0. */
  public static int hash(Class<?> type) {
    return StringIndex.EmbeddingSupport.hash(type.getName());
  }

  /** Slot of {@code type}, or -1. */
  public int indexOf(Class<?> type) {
    int[] hashes = this.hashes;
    Class<?>[] classes = this.classes;
    int h = hash(type);
    int mask = hashes.length - 1;
    for (int probes = 0; probes <= mask; probes++) {
      int i = (h + probes) & mask;
      int sh = hashes[i];
      if (sh == 0) {
        return -1;
      }
      if (sh == h && classes[i] == type) {
        return i;
      }
    }
    return -1;
  }

  public boolean contains(Class<?> type) {
    return indexOf(type) >= 0;
  }

  /** Table size: allocate parallel payload arrays of this length. */
  public int numSlots() {
    return hashes.length;
  }

  /**
   * Builds a slot-aligned {@code T[]}: {@code out[indexOf(c)] == fn.apply(c)} for every indexed
   * class; other slots stay {@code null}.
   */
  @SuppressWarnings("unchecked")
  public <T> T[] mapValues(Class<T> type, Function<Class<?>, T> fn) {
    T[] out = (T[]) Array.newInstance(type, classes.length);
    for (int slot = 0; slot < classes.length; slot++) {
      if (classes[slot] != null) {
        out[slot] = fn.apply(classes[slot]);
      }
    }
    return out;
  }

  /** Slot-aligned {@code int[]}; absent slots stay 0. See {@link #mapValues}. */
  public int[] mapIntValues(ToIntFunction<Class<?>> fn) {
    int[] out = new int[classes.length];
    for (int slot = 0; slot < classes.length; slot++) {
      if (classes[slot] != null) {
        out[slot] = fn.applyAsInt(classes[slot]);
      }
    }
    return out;
  }

  /** {@code data[indexOf(type)]}, or {@code null} when {@code type} is absent. */
  public <T> T lookup(T[] data, Class<?> type) {
    int slot = indexOf(type);
    return slot < 0 ? null : data[slot];
  }

  /** {@code data[indexOf(type)]}, or {@code defaultValue} when {@code type} is absent. */
  public int lookupOrDefault(int[] data, Class<?> type, int defaultValue) {
    int slot = indexOf(type);
    return slot < 0 ? defaultValue : data[slot];
  }

  private static void put(int[] hashes, Class<?>[] classes, Class<?> type, int h) {
    int mask = hashes.length - 1;
    for (int probes = 0; probes <= mask; probes++) {
      int i = (h + probes) & mask;
      if (hashes[i] == 0) {
        hashes[i] = h;
        classes[i] = type;
        return;
      }
      if (hashes[i] == h && classes[i] == type) {
        return; // already present
      }
    }
    throw new IllegalStateException("table full"); // impossible at the default load factor
  }
}
