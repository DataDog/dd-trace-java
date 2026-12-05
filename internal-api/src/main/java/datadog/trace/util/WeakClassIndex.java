package datadog.trace.util;

import java.lang.ref.WeakReference;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Concurrent set of classes that doesn't keep them from unloading: {@link ClassIndex} for classes
 * from application loaders, added at run time.
 *
 * <p>Classes are hashed by name and matched by identity, as in {@link ClassIndex}, so a lookup can
 * only miss, never match another class. Each slot holds one entry that is both the weak reference
 * and its cached hash, published with a single compare-and-set: readers see an empty slot or a
 * complete entry. Lookups take no lock.
 *
 * <p><b>No reference queue and no cleanup thread.</b> An entry whose class has unloaded reads as
 * cleared; it keeps its slot, so probe sequences stay intact, and {@link #add} reuses it for the
 * next class that probes there.
 *
 * <p><b>Bounded by construction.</b> The capacity is fixed: when every slot holds a live class,
 * {@link #add} returns false and the caller treats the class as absent. Size it for the set's
 * working size, not for every class an application might ever load.
 *
 * <p>Each entry is one {@link WeakReference}. Long-lived references to live classes are cheap for
 * the collector; this structure is not meant for sets that churn.
 */
public final class WeakClassIndex {
  /** The slot entry: a weak reference that carries its referent's hash. */
  private static final class Entry extends WeakReference<Class<?>> {
    final int hash;

    Entry(Class<?> type, int hash) {
      super(type);
      this.hash = hash;
    }
  }

  private final AtomicReferenceArray<Entry> slots;

  /** An index sized for {@code maxClasses} live classes. */
  public WeakClassIndex(int maxClasses) {
    this.slots = new AtomicReferenceArray<>(StringIndex.EmbeddingSupport.capacityFor(maxClasses));
  }

  public boolean contains(Class<?> type) {
    int h = ClassIndex.hash(type);
    int mask = slots.length() - 1;
    for (int probes = 0; probes <= mask; probes++) {
      Entry entry = slots.get((h + probes) & mask);
      if (entry == null) {
        return false;
      }
      if (entry.hash == h && entry.get() == type) {
        return true;
      }
    }
    return false;
  }

  /**
   * Adds {@code type}. Returns true if it is now present, or false if the index is full of live
   * classes.
   *
   * <p>Two threads adding the same class at once may both succeed into different slots; {@link
   * #contains} is unaffected.
   */
  public boolean add(Class<?> type) {
    int h = ClassIndex.hash(type);
    int mask = slots.length() - 1;
    for (int probes = 0; probes <= mask; probes++) {
      int i = (h + probes) & mask;
      Entry entry = slots.get(i);
      while (entry == null || entry.get() == null) {
        if (slots.compareAndSet(i, entry, new Entry(type, h))) {
          return true; // took an empty slot, or one whose class has unloaded
        }
        entry = slots.get(i);
      }
      if (entry.hash == h && entry.get() == type) {
        return true; // already present
      }
    }
    return false;
  }

  /** Number of slots, live or not; at least twice the capacity requested. */
  public int numSlots() {
    return slots.length();
  }
}
