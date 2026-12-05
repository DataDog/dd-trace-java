package datadog.trace.util;

import datadog.trace.api.internal.VisibleForTesting;
import java.lang.ref.WeakReference;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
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
 * cleared. It keeps its slot, so probe sequences stay intact, and {@link #add} reuses it for the
 * next class that probes there.
 *
 * <p><b>Bounded by construction.</b> At most {@code maxClasses} slots are taken, which keeps the
 * table at most half full so a miss stops early. When that limit is reached and some taken slots
 * belong to unloaded classes, {@link #add} rebuilds the table with only the live entries. When
 * every taken slot holds a live class, {@link #add} returns false and the caller treats the class
 * as absent. Size it for the set's working size, not for every class an application might load.
 *
 * <p>A class added while another thread rebuilds the table may be left out of the new table. That
 * only makes a later lookup miss, which callers must already handle.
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

  /** Slots plus the number taken, replaced together when the table is rebuilt. */
  private static final class Table {
    final AtomicReferenceArray<Entry> slots;
    final AtomicInteger used;

    Table(int size, int used) {
      this.slots = new AtomicReferenceArray<>(size);
      this.used = new AtomicInteger(used);
    }
  }

  private final int maxClasses;
  private final AtomicReference<Table> table;

  /** An index for at most {@code maxClasses} live classes. */
  public WeakClassIndex(int maxClasses) {
    this.maxClasses = maxClasses;
    this.table =
        new AtomicReference<>(new Table(StringIndex.EmbeddingSupport.capacityFor(maxClasses), 0));
  }

  public boolean contains(Class<?> type) {
    AtomicReferenceArray<Entry> slots = table.get().slots;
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
    Entry added = null;
    while (true) { // starts over when a racing add or rebuild changes the chosen slot
      Table current = table.get();
      AtomicReferenceArray<Entry> slots = current.slots;
      int mask = slots.length() - 1;
      int empty = -1;
      int cleared = -1;
      Entry clearedEntry = null;
      for (int probes = 0; probes <= mask; probes++) {
        int i = (h + probes) & mask;
        Entry entry = slots.get(i);
        if (entry == null) {
          empty = i;
          break;
        }
        Class<?> present = entry.get();
        if (present == null) {
          if (cleared < 0) {
            cleared = i;
            clearedEntry = entry;
          }
        } else if (entry.hash == h && present == type) {
          return true; // already present, possibly after a cleared slot
        }
      }
      if (added == null) {
        added = new Entry(type, h);
      }
      if (cleared >= 0) {
        if (slots.compareAndSet(cleared, clearedEntry, added)) {
          return true; // reused the slot of a class that has unloaded
        }
      } else if (empty >= 0 && reserveSlot(current)) {
        if (slots.compareAndSet(empty, null, added)) {
          return true;
        }
        current.used.decrementAndGet(); // lost the empty slot to a racing add
      } else if (!rebuild(current)) {
        return false; // every taken slot holds a live class
      }
    }
  }

  private boolean reserveSlot(Table current) {
    while (true) {
      int n = current.used.get();
      if (n >= maxClasses) {
        return false;
      }
      if (current.used.compareAndSet(n, n + 1)) {
        return true;
      }
    }
  }

  /**
   * Replaces {@code current} with a table of only its live entries. Returns false if there was
   * nothing to remove, true if this or a racing thread replaced it.
   */
  private boolean rebuild(Table current) {
    AtomicReferenceArray<Entry> slots = current.slots;
    int live = 0;
    boolean anyCleared = false;
    for (int i = 0; i < slots.length(); i++) {
      Entry entry = slots.get(i);
      if (entry != null) {
        if (entry.get() == null) {
          anyCleared = true;
        } else {
          live++;
        }
      }
    }
    if (!anyCleared) {
      return table.get() != current;
    }
    Table rebuilt = new Table(slots.length(), live);
    int mask = slots.length() - 1;
    for (int i = 0; i < slots.length(); i++) {
      Entry entry = slots.get(i);
      if (entry != null && entry.get() != null) {
        int j = entry.hash & mask;
        while (rebuilt.slots.get(j) != null) {
          j = (j + 1) & mask;
        }
        rebuilt.slots.set(j, entry); // not yet published, so a plain placement
      }
    }
    table.compareAndSet(current, rebuilt);
    return true;
  }

  /** Number of entries for {@code type}: at most one unless adds of it raced. */
  @VisibleForTesting
  int entriesFor(Class<?> type) {
    AtomicReferenceArray<Entry> slots = table.get().slots;
    int count = 0;
    for (int i = 0; i < slots.length(); i++) {
      Entry entry = slots.get(i);
      if (entry != null && entry.get() == type) {
        count++;
      }
    }
    return count;
  }
}
