package datadog.trace.api;

import datadog.trace.api.TagMap.BucketGroup;
import datadog.trace.api.TagMap.Entry;
import datadog.trace.api.TagMap.EntryReader;
import datadog.trace.api.function.TriConsumer;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;

/**
 * The hash {@link IdStore}: known tags in their own bucket array ({@link HashSupport}), keyed by
 * id, reading through to the frozen parent's id store.
 *
 * <p>The buckets are the exact state: a read probes them, and a local miss reads through to the
 * parent if there is one. Removing an inherited tag puts that tag's shared tombstone ({@link
 * Entry#tombstoneOf}) in the local buckets, so it allocates nothing. A tombstone is never counted,
 * iterated or returned.
 */
final class HashIdStore extends IdStore {
  /**
   * Creates the store for {@link TagMap#EMPTY}, which is frozen.
   *
   * @return an empty parentless store over one bucket
   */
  static HashIdStore createEmpty() {
    return new HashIdStore(new Object[1]);
  }

  /**
   * Walks the leaf's buckets, then each ancestor's, skipping tombstones and shadowed entries. It is
   * its own bucket walker, so a cursor is one allocation.
   */
  private static final class HashCursor extends HashSupport.BucketWalker implements Cursor {
    private final HashIdStore leaf;
    private HashIdStore level;

    HashCursor(HashIdStore leaf) {
      this.leaf = leaf;
      this.level = leaf;
      this.reset(leaf.buckets);
    }

    @Override
    public Entry next() {
      HashIdStore level = this.level;
      while (level != null) {
        Entry entry = this.nextEntry();
        if (entry != null) {
          if (!entry.tombstone
              && (level == this.leaf || this.leaf.parentEntryVisible(entry, level))) {
            return entry;
          }
          continue;
        }
        level = level.parent;
        this.level = level;
        if (level != null) {
          this.reset(level.buckets);
        }
      }
      return null;
    }
  }

  final Object[] buckets;

  /** Live local entries, not counting tombstones. */
  int count;

  /** The frozen parent's id store, or null. */
  final HashIdStore parent;

  /** Whether the buckets may hold a tombstone; a hint that keeps the common case on fast paths. */
  boolean hasTombstones;

  HashIdStore(IdStore parent) {
    this.buckets = HashSupport.newBuckets();
    this.parent = (HashIdStore) parent;
  }

  private HashIdStore(Object[] buckets) {
    this.buckets = buckets;
    this.parent = null;
  }

  @Override
  public Entry getEntry(long tagId) {
    if (!KnownTagCodec.isKnown(tagId)) {
      throw notKnown(tagId);
    }
    return this.getVisible(tagId);
  }

  /** The stored Entry is itself a stable reader, so this is {@link #getEntry}. */
  @Override
  public Entry getEntryReader(long tagId) {
    return this.getEntry(tagId);
  }

  /** {@link #getEntry} for a validated id. */
  private Entry getVisible(long tagId) {
    int hash = Entry.bucketHash(tagId);
    for (HashIdStore level = this; level != null; level = level.parent) {
      Entry local = HashSupport.findById(level.buckets, hash, tagId);
      if (local != null) {
        return local.tombstone ? null : local; // a tombstone stops read-through
      }
    }
    return null;
  }

  @Override
  public Object load(long tagId) {
    Entry entry = this.getEntry(tagId);
    return entry == null ? null : entry.objectValue();
  }

  /**
   * The bulk read, scanning this store's entries against the lookup when the span holds fewer tags
   * than the lookup has known names: each entry's id indexes straight into the lookup ({@link
   * TagLookup#indexBySerial}), so the cost follows the span's tag count. An ancestor's entry counts
   * only when no nearer level holds that id, as the cursor has it.
   */
  @Override
  Object[] fill(TagLookup lookup, boolean asStrings, @Nullable Object[] out) {
    int entries = 0;
    for (HashIdStore level = this; level != null; level = level.parent) {
      entries += level.count;
    }
    if (!lookup.scanBeats(entries)) {
      return this.probe(lookup, asStrings, out);
    }
    for (HashIdStore level = this; level != null; level = level.parent) {
      Object[] buckets = level.buckets;
      for (int b = 0; b < buckets.length; ++b) {
        Object bucket = buckets[b];
        if (bucket instanceof Entry) {
          out = this.scatter((Entry) bucket, level, lookup, asStrings, out);
        } else if (bucket instanceof BucketGroup) {
          for (BucketGroup group = (BucketGroup) bucket; group != null; group = group.prev) {
            for (int j = 0; j < BucketGroup.LEN; ++j) {
              Entry entry = group._entryAt(j);
              if (entry != null) {
                out = this.scatter(entry, level, lookup, asStrings, out);
              }
            }
          }
        }
      }
    }
    return out;
  }

  /** The bulk read by a lookup per known name, converting each entry found directly. */
  private Object[] probe(TagLookup lookup, boolean asStrings, Object[] out) {
    long[] ids = lookup.ids;
    for (int i = 0; i < ids.length; i++) {
      if (ids[i] != 0) {
        Entry entry = this.getEntry(ids[i]);
        if (entry != null) {
          if (out == null) {
            out = lookup.newResult(asStrings);
          }
          out[i] = asStrings ? entry.stringValue() : entry.objectValue();
        }
      }
    }
    return out;
  }

  /** Writes {@code entry} to its lookup position if the lookup wants it and it's visible here. */
  private Object[] scatter(
      Entry entry, HashIdStore level, TagLookup lookup, boolean asStrings, Object[] out) {
    if (entry.tombstone) {
      return out;
    }
    int serial = KnownTagCodec.serialNum(entry.tagHash);
    short[] indexBySerial = lookup.indexBySerial;
    int i = serial < indexBySerial.length ? indexBySerial[serial] : -1;
    if (i < 0 || (level != this && !this.parentEntryVisible(entry, level))) {
      return out;
    }
    if (out == null) {
      out = lookup.newResult(asStrings);
    }
    Object converted = asStrings ? entry.stringValue() : entry.objectValue();
    // every name with this id: a repeated name, or another spelling of the same tag
    for (int k = i; k >= 0; k = lookup.nextSameId[k]) {
      out[k] = converted;
    }
    return out;
  }

  @Override
  public String loadString(long tagId) {
    Entry entry = this.getEntry(tagId);
    return entry == null ? null : entry.stringValue();
  }

  @Override
  public void store(long tagId, @Nonnull Object value) {
    this.put(Entry.newAnyEntry(tagId, value));
  }

  @Override
  public void store(long tagId, @Nonnull CharSequence value) {
    this.put(Entry.newObjectEntry(tagId, value));
  }

  @Override
  public void store(long tagId, boolean value) {
    this.put(Entry.newBooleanEntry(tagId, value));
  }

  @Override
  public void store(long tagId, int value) {
    this.put(Entry.newIntEntry(tagId, value));
  }

  @Override
  public void store(long tagId, long value) {
    this.put(Entry.newLongEntry(tagId, value));
  }

  @Override
  public void store(long tagId, float value) {
    this.put(Entry.newFloatEntry(tagId, value));
  }

  @Override
  public void store(long tagId, double value) {
    this.put(Entry.newDoubleEntry(tagId, value));
  }

  @Override
  public void put(EntryReader entryReader) {
    Entry entry = entryReader.entry();
    if (entry == null) {
      return; // a reader with no entry is a no-op, as for TagMap.set
    }
    Entry replaced = HashSupport.put(this.buckets, entry);
    if (replaced == null || replaced.tombstone) {
      this.count++; // a tombstone replaced is a removal undone: no prior local entry
    }
  }

  @Override
  public Entry getAndPut(EntryReader entryReader) {
    Entry entry = entryReader.entry();
    if (entry == null) {
      return null; // a reader with no entry is a no-op
    }
    Entry replaced = HashSupport.put(this.buckets, entry);
    if (replaced != null && !replaced.tombstone) {
      return replaced; // replaced a local entry -> that is the prior value
    }
    this.count++;
    HashIdStore parent = this.parent;
    if (replaced != null || parent == null) {
      return null; // it was tombstoned, so not visible, or nothing to inherit
    }
    return parent.getVisible(entry.tagHash);
  }

  @Override
  public void remove(long tagId) {
    this.getAndRemove(tagId); // the prior Entry already exists: returning it costs nothing
  }

  @Override
  public Entry getAndRemove(long tagId) {
    if (!KnownTagCodec.isKnown(tagId)) {
      throw notKnown(tagId);
    }
    int hash = Entry.bucketHash(tagId);

    Entry local = HashSupport.findById(this.buckets, hash, tagId);
    if (local != null) {
      if (local.tombstone) {
        return null; // already removed
      }
      HashSupport.remove(this.buckets, hash, local.tag);
      this.count--;
    }
    HashIdStore parent = this.parent;
    if (parent != null) {
      // Read-through: hide an inherited value with a tombstone. The prior *visible* value is the
      // local entry if there was one, otherwise the inherited one.
      Entry inherited = parent.getVisible(tagId);
      if (inherited != null) {
        HashSupport.put(this.buckets, Entry.tombstoneOf(tagId));
        this.hasTombstones = true;
        return local != null ? local : inherited;
      }
    }
    return local;
  }

  @Override
  int size() {
    return this.parent == null ? this.count : this.count + this.visibleParentCount();
  }

  /** Ancestor entries not shadowed or tombstoned by a nearer level, nearest-level-wins. */
  private int visibleParentCount() {
    // a plain loop, not forEachParent: counting through a lambda would allocate a counter
    int count = 0;
    for (HashIdStore ancestor = this.parent; ancestor != null; ancestor = ancestor.parent) {
      Object[] parentBuckets = ancestor.buckets;
      for (int i = 0; i < parentBuckets.length; ++i) {
        Object bucket = parentBuckets[i];
        if (bucket instanceof Entry) {
          Entry entry = (Entry) bucket;
          if (!entry.tombstone && this.parentEntryVisible(entry, ancestor)) {
            count++;
          }
        } else if (bucket instanceof BucketGroup) {
          for (BucketGroup group = (BucketGroup) bucket; group != null; group = group.prev) {
            for (int j = 0; j < BucketGroup.LEN; ++j) {
              Entry entry = group._entryAt(j);
              if (entry != null && !entry.tombstone && this.parentEntryVisible(entry, ancestor)) {
                count++;
              }
            }
          }
        }
      }
    }
    return count;
  }

  @Override
  boolean isEmpty() {
    if (this.count != 0) {
      return false;
    }
    HashIdStore parent = this.parent;
    if (parent == null) {
      return true;
    }
    if (!this.hasTombstones) {
      return parent.isEmpty(); // nothing hidden: the parent's tags are all visible
    }
    return this.visibleParentCount() == 0;
  }

  @Override
  boolean isDefinitelyEmpty() {
    for (HashIdStore level = this; level != null; level = level.parent) {
      if (level.count != 0) {
        return false;
      }
    }
    return true;
  }

  @Override
  int estimateSize() {
    int total = 0;
    for (HashIdStore level = this; level != null; level = level.parent) {
      total += level.count;
    }
    return total;
  }

  @Override
  boolean hasParent() {
    return this.parent != null;
  }

  /**
   * Checks whether an ancestor's entry shows through this leaf.
   *
   * @param parentEntry an entry held by {@code fromAncestor}
   * @param fromAncestor the ancestor level holding {@code parentEntry}
   * @return whether no nearer level holds an entry or a tombstone for the entry's tag
   */
  boolean parentEntryVisible(Entry parentEntry, HashIdStore fromAncestor) {
    long tagId = parentEntry.tagHash;
    int hash = parentEntry.hash();
    for (HashIdStore nearer = this; nearer != fromAncestor; nearer = nearer.parent) {
      if (HashSupport.findById(nearer.buckets, hash, tagId) != null) {
        return false;
      }
    }
    return true;
  }

  @Override
  void forEach(Consumer<? super EntryReader> consumer) {
    if (this.hasTombstones) {
      HashSupport.forEachLive(this.buckets, consumer);
    } else {
      HashSupport.forEach(this.buckets, consumer);
    }
    if (this.parent != null) {
      this.forEachParent(consumer, null, (c, unused, entry) -> c.accept(entry));
    }
  }

  @Override
  <T> void forEach(T thisObj, BiConsumer<T, ? super EntryReader> consumer) {
    if (this.hasTombstones) {
      HashSupport.forEachLive(this.buckets, thisObj, consumer);
    } else {
      HashSupport.forEach(this.buckets, thisObj, consumer);
    }
    if (this.parent != null) {
      this.forEachParent(thisObj, consumer, (t, c, entry) -> c.accept(t, entry));
    }
  }

  @Override
  <T> void forEachLocal(T thisObj, BiConsumer<T, ? super EntryReader> consumer) {
    if (this.hasTombstones) {
      HashSupport.forEachLive(this.buckets, thisObj, consumer);
    } else {
      HashSupport.forEach(this.buckets, thisObj, consumer);
    }
  }

  @Override
  <T, U> void forEach(T thisObj, U otherObj, TriConsumer<T, U, ? super EntryReader> consumer) {
    if (this.hasTombstones) {
      HashSupport.forEachLive(this.buckets, thisObj, otherObj, consumer);
    } else {
      HashSupport.forEach(this.buckets, thisObj, otherObj, consumer);
    }
    if (this.parent != null) {
      this.forEachParent(thisObj, otherObj, consumer);
    }
  }

  private <T, U> void forEachParent(
      T thisObj, U otherObj, TriConsumer<T, U, ? super EntryReader> consumer) {
    for (HashIdStore ancestor = this.parent; ancestor != null; ancestor = ancestor.parent) {
      Object[] parentBuckets = ancestor.buckets;
      for (int i = 0; i < parentBuckets.length; ++i) {
        Object bucket = parentBuckets[i];
        if (bucket instanceof Entry) {
          Entry entry = (Entry) bucket;
          if (!entry.tombstone && this.parentEntryVisible(entry, ancestor)) {
            consumer.accept(thisObj, otherObj, entry);
          }
        } else if (bucket instanceof BucketGroup) {
          for (BucketGroup group = (BucketGroup) bucket; group != null; group = group.prev) {
            for (int j = 0; j < BucketGroup.LEN; ++j) {
              Entry entry = group._entryAt(j);
              if (entry != null && !entry.tombstone && this.parentEntryVisible(entry, ancestor)) {
                consumer.accept(thisObj, otherObj, entry);
              }
            }
          }
        }
      }
    }
  }

  @Override
  Cursor cursor() {
    return new HashCursor(this);
  }

  @Override
  IdStore copy() {
    HashIdStore copy = new HashIdStore(this.parent);
    HashSupport.copyInto(copy.buckets, this.buckets);
    copy.count = this.count;
    copy.hasTombstones = this.hasTombstones;
    return copy;
  }

  @Override
  void putAllLocal(IdStore other) {
    HashIdStore that = (HashIdStore) other;
    assert that.parent == null : "putAllLocal copies only a parentless store";
    if (that.count == 0) {
      return;
    }
    if (this.hasTombstones) {
      // A bucket merge would count a replaced tombstone as a replacement, so put one at a time.
      HashSupport.forEachLive(that.buckets, this, (self, entryReader) -> self.put(entryReader));
      return;
    }
    if (this.count == 0) {
      HashSupport.copyInto(this.buckets, that.buckets);
      this.count = that.count;
    } else {
      this.count += HashSupport.merge(this.buckets, that.buckets);
    }
  }

  @Override
  void fillMapLocal(Map<? super String, Object> map) {
    assert this.parent == null : "fillMapLocal is for a parentless store";
    HashSupport.fillMap(this.buckets, map);
  }

  @Override
  void fillStringMapLocal(Map<? super String, ? super String> map) {
    assert this.parent == null : "fillStringMapLocal is for a parentless store";
    HashSupport.fillStringMap(this.buckets, map);
  }

  @Override
  void checkIntegrity() {
    HashSupport.checkBuckets(this.buckets);
    if (this.count != this.computeSize()) {
      throw new IllegalStateException("incorrect size");
    }
  }

  @Override
  int computeSize() {
    return HashSupport.count(this.buckets);
  }

  @Override
  String toInternalString() {
    return HashSupport.toInternalString(this.buckets);
  }
}
