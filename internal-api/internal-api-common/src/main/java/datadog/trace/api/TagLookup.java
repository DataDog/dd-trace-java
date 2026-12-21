package datadog.trace.api;

import java.util.Arrays;
import javax.annotation.Nullable;

/**
 * A fixed set of tag names, resolved once, for a consumer that reads the same tags from every span
 * (client-side stats reads its peer tags from each one). Each name is resolved to its known-tag id,
 * or marked custom, and to the ids it falls back to on inbound and outbound spans (see {@link
 * KnownTagCodec#directionalKeyOf}), so reading the set costs no name resolution per span. The slot
 * bits of all of those ids are folded into one mask per level, which lets a dense store rule out
 * the whole set with a mask test: a span that holds none of the tags pays a few bit operations, not
 * a lookup per name.
 *
 * <p>Build one when the set of names is known (e.g. when the agent advertises its peer tags) and
 * reuse it; it's immutable and safe to share across threads.
 */
public final class TagLookup {
  private static final long[] NO_IDS = new long[0];
  private static final int[] NO_INDEXES = new int[0];

  final String[] names;

  /** The known-tag id of each name, or 0 for a custom tag. */
  final long[] ids;

  /** Per known id: its serial, slot bit and level in a dense store, precomputed. */
  final char[] serials;

  final long[] bits;
  final int[] levels;

  /**
   * For each known-tag serial, the index of the name that has it, or -1: the membership test and
   * the output position for a store that scans its own entries instead of probing for each name.
   */
  final short[] indexBySerial;

  /**
   * For each name, the next index whose name has the same known-tag id, or -1. Two spellings of one
   * tag ({@code http.method}, {@code http.request.method}), or a repeated name, share an id; a scan
   * that finds the id fills every one of them, following this chain from {@link #indexBySerial}.
   */
  final short[] nextSameId;

  /** The number of names that are known tags. */
  final int knownCount;

  /** The indexes of the custom names, which are looked up by name. */
  final int[] customIndexes;

  /** The id each name falls back to on an inbound span when the plain lookup misses, or 0. */
  final long[] inboundIds;

  /** The id each name falls back to on an outbound span when the plain lookup misses, or 0. */
  final long[] outboundIds;

  /** Whether any name is an intercepted known tag, which a span may serve from a field. */
  final boolean hasIntercepted;

  /** The indexes of the names that fall back to a direction-scoped id. */
  final int[] directionalIndexes;

  /** The slot bits of every span-level id above, plain and directional. */
  final long spanMask;

  /** The slot bits of every trace-level id above, plain and directional. */
  final long traceMask;

  private TagLookup(String[] names) {
    int n = names.length;
    this.names = names;
    long[] ids = new long[n];
    long[] inbound = new long[n];
    long[] outbound = new long[n];
    char[] serials = new char[n];
    long[] bits = new long[n];
    int[] levels = new int[n];
    int[] custom = new int[n];
    int customCount = 0;
    int[] directional = new int[n];
    int directionalCount = 0;
    boolean intercepted = false;
    long span = 0L;
    long trace = 0L;
    for (int i = 0; i < n; i++) {
      long id = KnownTagCodec.keyOf(names[i]);
      ids[i] = id;
      if (id == 0) {
        custom[customCount++] = i;
      } else {
        intercepted |= KnownTagCodec.isIntercepted(id);
        serials[i] = (char) KnownTagCodec.serialNum(id);
        bits[i] = DenseIdStore.slotBit(id);
        levels[i] = DenseIdStore.levelOf(id);
      }
      inbound[i] = KnownTagCodec.directionalKeyOf(names[i], KnownTagCodec.DIRECTION_INBOUND);
      outbound[i] = KnownTagCodec.directionalKeyOf(names[i], KnownTagCodec.DIRECTION_OUTBOUND);
      if (inbound[i] != 0 || outbound[i] != 0) {
        directional[directionalCount++] = i;
      }
      for (long each : new long[] {id, inbound[i], outbound[i]}) {
        if (each != 0) {
          if (DenseIdStore.levelOf(each) == DenseIdStore.TRACE_LEVEL) {
            trace |= DenseIdStore.slotBit(each);
          } else {
            span |= DenseIdStore.slotBit(each);
          }
        }
      }
    }
    this.ids = n == 0 ? NO_IDS : ids;
    short[] indexBySerial = new short[KnownTagCodec.serialLimit()];
    Arrays.fill(indexBySerial, (short) -1);
    short[] nextSameId = new short[n];
    int knownCount = 0;
    // backwards, so each serial's chain runs in name order from its first index
    for (int i = n - 1; i >= 0; i--) {
      nextSameId[i] = -1;
      if (ids[i] != 0) {
        int serial = KnownTagCodec.serialNum(ids[i]);
        nextSameId[i] = indexBySerial[serial];
        indexBySerial[serial] = (short) i;
        knownCount++;
      }
    }
    this.indexBySerial = indexBySerial;
    this.nextSameId = nextSameId;
    this.knownCount = knownCount;
    this.serials = serials;
    this.bits = bits;
    this.levels = levels;
    this.customIndexes = customCount == 0 ? NO_INDEXES : Arrays.copyOf(custom, customCount);
    this.directionalIndexes =
        directionalCount == 0 ? NO_INDEXES : Arrays.copyOf(directional, directionalCount);
    this.inboundIds = directionalCount == 0 ? NO_IDS : inbound;
    this.outboundIds = directionalCount == 0 ? NO_IDS : outbound;
    this.hasIntercepted = intercepted;
    this.spanMask = span;
    this.traceMask = trace;
  }

  /**
   * Whether a store holding {@code entries} entries should scan them against this lookup rather
   * than probe for each known name: scanning costs a table load per entry, probing a lookup per
   * name. The scan records the names it has resolved in a 64-bit mask, so it needs at most 64
   * names.
   */
  boolean scanBeats(int entries) {
    return names.length <= 64 && entries < knownCount;
  }

  /** A lookup over {@code names}, read in this order. */
  public static TagLookup of(String... names) {
    return new TagLookup(names.clone());
  }

  /**
   * A lookup over the known tags {@code tagIds}, read in this order: each id reads as its
   * Datadog-namespace name. A directional id ({@code KnownTags.Outbound.SERVER_ADDRESS}) already
   * names the tag for its direction, so it gets no direction-scoped fallback.
   *
   * @throws IllegalArgumentException if an id is not a known tag
   */
  public static TagLookup of(long... tagIds) {
    String[] names = new String[tagIds.length];
    for (int i = 0; i < tagIds.length; i++) {
      String name = KnownTagCodec.nameOf(tagIds[i]);
      if (name == null) {
        throw new IllegalArgumentException("not a known tag id: " + tagIds[i]);
      }
      names[i] = name;
    }
    return new TagLookup(names);
  }

  /**
   * The first index whose name is the known tag {@code tagId}, or -1; {@link #nextIndexOfSameTag}
   * gives the rest.
   */
  public int indexOf(long tagId) {
    if (!KnownTagCodec.isKnown(tagId)) {
      return -1;
    }
    int serial = KnownTagCodec.serialNum(tagId);
    return serial < indexBySerial.length ? indexBySerial[serial] : -1;
  }

  /** The next index after {@code i} whose name is the same known tag, or -1. */
  public int nextIndexOfSameTag(int i) {
    return nextSameId[i];
  }

  /** Whether any name is an intercepted known tag (see {@link KnownTagCodec#isIntercepted}). */
  public boolean hasIntercepted() {
    return hasIntercepted;
  }

  /**
   * A result array for this lookup, parallel to its names: a {@code String[]} for a read of string
   * forms, so the caller can cast it back, else an {@code Object[]}.
   */
  public Object[] newResult(boolean asStrings) {
    int n = names.length;
    return asStrings ? new String[n] : new Object[n];
  }

  /**
   * Sets index {@code i} of a result array ({@link #newResult}) to {@code value}, already in the
   * read's form, allocating the array only to hold a non-null value.
   *
   * @return {@code out}, the allocated array, or null when {@code out} was null and {@code value}
   *     is null
   */
  @Nullable
  public Object[] put(@Nullable Object[] out, boolean asStrings, int i, @Nullable Object value) {
    if (out == null) {
      if (value == null) {
        return null;
      }
      out = newResult(asStrings);
    }
    out[i] = value;
    return out;
  }

  /**
   * {@link #put} at index {@code i} and every later index of the same known tag ({@link
   * #nextIndexOfSameTag}): a repeated name, or another spelling of the same tag.
   */
  @Nullable
  public Object[] putSameTag(
      @Nullable Object[] out, boolean asStrings, int i, @Nullable Object value) {
    for (int k = i; k >= 0; k = nextSameId[k]) {
      out = put(out, asStrings, k, value);
    }
    return out;
  }

  /** The number of names. */
  public int size() {
    return names.length;
  }

  /** The {@code i}th name. */
  public String name(int i) {
    return names[i];
  }

  /** Whether any name is a custom tag, which can only be read by name. */
  public boolean hasCustom() {
    return customIndexes.length != 0;
  }

  /** Whether any name falls back to a direction-scoped id. */
  public boolean hasDirectional() {
    return directionalIndexes.length != 0;
  }

  /** The number of names that fall back to a direction-scoped id. */
  public int directionalCount() {
    return directionalIndexes.length;
  }

  /** The index (into the names) of the {@code k}th name with a direction-scoped fallback. */
  public int directionalIndex(int k) {
    return directionalIndexes[k];
  }

  /** The number of custom names. */
  public int customCount() {
    return customIndexes.length;
  }

  /** The index (into the names) of the {@code k}th custom name. */
  public int customIndex(int k) {
    return customIndexes[k];
  }

  /** The fallback id of the {@code i}th name for a span of {@code direction}, or 0. */
  public long directionalId(int i, int direction) {
    if (directionalIndexes.length == 0) {
      return 0;
    }
    if (direction == KnownTagCodec.DIRECTION_INBOUND) {
      return inboundIds[i];
    }
    return direction == KnownTagCodec.DIRECTION_OUTBOUND ? outboundIds[i] : 0;
  }
}
