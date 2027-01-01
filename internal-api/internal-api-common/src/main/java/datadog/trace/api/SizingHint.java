package datadog.trace.api;

import datadog.contract.Restricted;
import datadog.trace.api.internal.VisibleForTesting;
import datadog.trace.util.FlatHashtable;
import javax.annotation.Nullable;

/**
 * Opaque per-operation dense-store sizing hint, and a self-contained {@link FlatHashtable.D1}
 * entry: it carries everything the probe compares (the operation name as the {@link
 * FlatHashtable.D1.Entry} key, plus the cached hash from {@link FlatHashtable.Entry#hash}) and the
 * tuned payload ({@link #size}). Holding key, hash, and value in ONE object behind ONE array slot
 * is deliberate — entry publication is a single reference store, so a reader sees {@code null} or a
 * complete entry (never a torn one), and the {@code final} identity fields are visible even under
 * racy publication (JMM final-field guarantee). That sidesteps the memory-ordering / visibility
 * problems parallel key/hash/value arrays would create, no volatile or atomics.
 *
 * <p>Opaque to everything outside {@code datadog.trace.api}: {@link #forOperation} is the entry
 * point. The {@link FlatHashtable.D1.Entry} members it inherits ({@code key()}, {@code matches},
 * {@code hash}) are for the table's probe only; callers should just hold the returned reference.
 * {@link DenseIdStore} reads {@link #size()} to size a span's fresh store and feeds sizes back
 * through {@link #record} (best-effort max, see {@link IdStore#recordSize}) wherever a span's size
 * is recorded: when its trace is written or dropped, at serialization, and before a removal shrinks
 * the store. {@link SizingHintTable} mints them.
 */
@Restricted(allowedIn = {"datadog.trace.core"})
public final class SizingHint extends FlatHashtable.D1.Entry<String> {
  // Payload: the tuned dense-store size. Plain racy int, updated best-effort max (see
  // IdStore#recordSize -- not strictly monotonic under concurrent finishes). A stale/lost/lowered
  // read only mis-sizes an array (over/under-provision), never corrupts tag data, so no
  // synchronization. Not safely published by a racing create either (FlatHashtable class doc): a
  // reader may see the default 0, which DenseIdStore treats as "no presize" -- benign.
  private int size;
  // When true, size is fixed and record won't grow it. For the shared overflow hint (a
  // HETEROGENEOUS catch-all for over-budget operations): self-tuning it toward the observed max
  // would converge to the max across unlike sharers and over-provision the lean ones.
  private final boolean capped;

  /**
   * The hint for spans of {@code operationName}, in the entry-span or child-span lane; null when
   * the dense store is off (constant-folded), there is no operation name, or the name is longer
   * than {@link SizingHintTable#MAX_OPERATION_NAME_LENGTH}. See {@link SizingHintTable#hintFor}.
   */
  @Nullable
  public static SizingHint forOperation(@Nullable CharSequence operationName, boolean entrySpan) {
    return SizingHintTable.hintFor(operationName, entrySpan);
  }

  /**
   * A fresh, uncapped hint for {@code operationName}, seeded at {@link SizingHintTable#SEED_SIZE}.
   */
  SizingHint(String operationName) {
    this(operationName, SizingHintTable.SEED_SIZE, false);
  }

  SizingHint(String operationName, int seedSize, boolean capped) {
    super(operationName);
    this.size = seedSize;
    this.capped = capped;
  }

  /**
   * The tuned size: how many slots to presize a fresh store with, or 0 for none.
   */
  int size() {
    return this.size;
  }

  /**
   * Whether this hint's size is fixed: the shared overflow hint's is.
   */
  @VisibleForTesting
  boolean capped() {
    return this.capped;
  }

  /**
   * Feeds back a store's {@code used} slot count: raises the size to it (best-effort racy max, a
   * benign plain-int write), unless this hint is capped.
   */
  void record(int used) {
    if (!this.capped && used > this.size) {
      this.size = used;
    }
  }
}
