package com.datadog.openfeature.internal.flagevaluation;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

final class FlagEvaluationAggregator {
  private static int hash(Object first, Object second, Object third) {
    return 31 * 31 * java.util.Objects.hashCode(first)
        + 31 * java.util.Objects.hashCode(second)
        + java.util.Objects.hashCode(third);
  }

  private static int addToHash(int hash, Object value) {
    return 31 * hash + java.util.Objects.hashCode(value);
  }

  private static int addToHash(int hash, boolean value) {
    return 31 * hash + Boolean.hashCode(value);
  }

  // Design assumptions — document the scale we sized for
  static final int EXPECTED_FLAG_COUNT = 2_500;
  static final int EXPECTED_FULL_BUCKETS_PER_FLAG = 50;
  static final int EXPECTED_USERS_PER_FLAG = 1_000;
  static final int PER_FLAG_HEADROOM_MULTIPLIER = 10;
  static final int EXPECTED_DEGRADED_BUCKETS_PER_FLAG = 10;
  // Derived sizing — show the math behind the bucket caps below
  // 125_000
  static final int FULL_BUCKET_SIZING_BASIS = EXPECTED_FLAG_COUNT * EXPECTED_FULL_BUCKETS_PER_FLAG;
  // 10_000
  static final int PER_FLAG_BUCKET_SIZING_BASIS =
      PER_FLAG_HEADROOM_MULTIPLIER * EXPECTED_USERS_PER_FLAG;
  // 25_000
  static final int DEGRADED_BUCKET_SIZING_BASIS =
      EXPECTED_FLAG_COUNT * EXPECTED_DEGRADED_BUCKETS_PER_FLAG;
  // Enforced bucket caps
  // nearest power of two above FULL_BUCKET_SIZING_BASIS
  static final int GLOBAL_CAP = 131_072;
  static final int PER_FLAG_CAP = PER_FLAG_BUCKET_SIZING_BASIS;
  // nearest power of two above DEGRADED_BUCKET_SIZING_BASIS
  static final int DEGRADED_CAP = 32_768;
  private static final byte CTX_TAG_STRING = 's';
  private static final byte CTX_TAG_BOOL = 'b';
  private static final byte CTX_TAG_INT = 'i';
  private static final byte CTX_TAG_LONG = 'l';
  private static final byte CTX_TAG_FLOAT = 'f';
  private static final byte CTX_TAG_DOUBLE = 'd';
  private static final byte CTX_TAG_OTHER = 'o';
  final Map<FullKey, EvalBucket> fullTier = new HashMap<>();
  final Map<DegradedKey, EvalBucket> degradedTier = new HashMap<>();
  final Map<String, Integer> perFlagCount = new HashMap<>();
  final AtomicLong droppedDegradedOverflow = new AtomicLong(0);
  final AtomicInteger globalFullCount = new AtomicInteger(0);
  // One shared key and map for each distinct feature set in the flush window, so buckets of many
  // subjects do not each keep their own copy until the flush.
  final Map<String, FeatureSet> featureSets = new HashMap<>();

  void aggregate(final FlagEvalEvent event) {
    final boolean isDefault = event.variant == null;
    final boolean observeFullEvaluationData = event.observeFullEvaluationData;
    // On the protected path the context is dropped on emit, so it must not fragment buckets or be
    // stored — otherwise a high-cardinality field (request_id, timestamp) blows out PER_FLAG_CAP
    // and spills every subsequent evaluation into the degraded tier.
    final Map<String, Object> prunedAttrs = observeFullEvaluationData ? event.attrs : null;
    final String ctxKey = observeFullEvaluationData ? canonicalContextKey(prunedAttrs) : "";
    // Features come from the flag configuration, not the evaluation context, so they split buckets
    // in both tiers and whatever the consent: rows with different features must not merge.
    final FeatureSet featureSet = featureSet(event.features);
    final String featuresKey = featureSet.key;
    final FullKey fullKey = buildFullKey(event, ctxKey, featuresKey);

    EvalBucket bucket = fullTier.get(fullKey);
    if (bucket != null) {
      bucket.merge(event.evalTimeMs, isDefault);
      bucket.observeFullEvaluationData &= observeFullEvaluationData;
      return;
    }

    final int flagCount = perFlagCount.getOrDefault(event.flagKey, 0);
    if (globalFullCount.get() < GLOBAL_CAP && flagCount < PER_FLAG_CAP) {
      fullTier.put(
          fullKey,
          new EvalBucket(
              event.flagKey,
              event.variant,
              event.allocationKey,
              event.targetingKey,
              event.errorMessage,
              event.evalTimeMs,
              isDefault,
              prunedAttrs,
              observeFullEvaluationData,
              featureSet.features
          )
      );
      globalFullCount.incrementAndGet();
      perFlagCount.put(event.flagKey, flagCount + 1);
      return;
    }

    final DegradedKey degradedKey = buildDegradedKey(event, featuresKey);
    bucket = degradedTier.get(degradedKey);
    if (bucket != null) {
      bucket.merge(event.evalTimeMs, isDefault);
      bucket.observeFullEvaluationData &= observeFullEvaluationData;
      return;
    }

    if (degradedTier.size() < DEGRADED_CAP) {
      degradedTier.put(
          degradedKey,
          new EvalBucket(
              event.flagKey,
              event.variant,
              event.allocationKey,
              null,
              event.errorMessage,
              event.evalTimeMs,
              isDefault,
              null,
              observeFullEvaluationData,
              featureSet.features
          )
      );
      return;
    }

    droppedDegradedOverflow.incrementAndGet();
  }

  boolean isEmpty() {
    return fullTier.isEmpty() && degradedTier.isEmpty();
  }

  int fullTierSize() {
    return fullTier.size();
  }

  long degradedEvaluationCount() {
    long count = 0;
    for (final EvalBucket bucket : degradedTier.values()) {
      count += bucket.count;
    }
    return count;
  }

  int bucketCount() {
    return fullTier.size() + degradedTier.size();
  }

  Iterable<EvalBucket> fullBuckets() {
    return fullTier.values();
  }

  Iterable<EvalBucket> degradedBuckets() {
    return degradedTier.values();
  }

  void clear() {
    fullTier.clear();
    degradedTier.clear();
    this.featureSets.clear();
    perFlagCount.clear();
    globalFullCount.set(0);
  }

  private FeatureSet featureSet(final Map<String, Object> features) {
    if (features == null || features.isEmpty()) {
      return FeatureSet.NONE;
    }
    final String key = canonicalContextKey(features);
    FeatureSet featureSet = this.featureSets.get(key);
    if (featureSet == null) {
      featureSet = new FeatureSet(key, features);
      this.featureSets.put(key, featureSet);
    }
    return featureSet;
  }

  static final class FeatureSet {
    static final FeatureSet NONE = new FeatureSet("", Collections.<String, Object>emptyMap());
    final String key;
    final Map<String, Object> features;

    FeatureSet(final String key, final Map<String, Object> features) {
      this.key = key;
      this.features = features;
    }
  }

  AggregatedState snapshot() {
    return new AggregatedState(
        new HashMap<>(fullTier),
        new HashMap<>(degradedTier),
        droppedDegradedOverflow.get()
    );
  }

  void simulateFullTierAtCap() {
    for (int i = globalFullCount.get(); i < GLOBAL_CAP; i++) {
      final String key = "synthetic-full-" + i;
      fullTier.put(
          new FullKey(key, "on", "alloc", false, null, null, "", false, ""),
          new EvalBucket(key, "on", "alloc", null, null, 1L, false, null, false, null)
      );
      globalFullCount.incrementAndGet();
      perFlagCount.merge(key, 1, Integer::sum);
    }
  }

  void simulateDegradedTierAtCap() {
    for (int i = degradedTier.size(); i < DEGRADED_CAP; i++) {
      final String key = "synthetic-dg-" + i;
      degradedTier.put(
          new DegradedKey(key, "on", "alloc", false, null, ""),
          new EvalBucket(key, "on", "alloc", null, null, 1L, false, null, false, null)
      );
    }
  }

  void addDegradedBucketForTest(
      final String flagKey,
      final String variant,
      final String allocationKey,
      final String errorMessage,
      final long evalTimeMs
  ) {
    degradedTier.put(
        new DegradedKey(flagKey, variant, allocationKey, variant == null, errorMessage, ""),
        new EvalBucket(
            flagKey,
            variant,
            allocationKey,
            null,
            errorMessage,
            evalTimeMs,
            variant == null,
            null,
            false,
            null
        )
    );
  }

  private static FullKey buildFullKey(
      final FlagEvalEvent event,
      final String ctxKey,
      final String featuresKey
  ) {
    return new FullKey(
        event.flagKey,
        event.variant,
        event.allocationKey,
        event.variant == null,
        event.errorMessage,
        event.targetingKey,
        ctxKey,
        event.observeFullEvaluationData,
        featuresKey
    );
  }

  private static DegradedKey buildDegradedKey(final FlagEvalEvent event, final String featuresKey) {
    return new DegradedKey(
        event.flagKey,
        event.variant,
        event.allocationKey,
        event.variant == null,
        event.errorMessage,
        featuresKey
    );
  }

  static String canonicalContextKey(final Map<String, Object> prunedAttrs) {
    if (prunedAttrs == null || prunedAttrs.isEmpty()) {
      return "";
    }
    final Map<String, Object> sorted =
        (prunedAttrs instanceof TreeMap) ? prunedAttrs : new TreeMap<>(prunedAttrs);
    final StringBuilder sb = new StringBuilder();
    for (final Map.Entry<String, Object> entry : sorted.entrySet()) {
      appendLengthDelimited(sb, entry.getKey());
      appendContextValue(sb, entry.getValue());
    }
    return sb.toString();
  }

  private static final String HEX_ZEROS = "00000000";

  private static void appendLengthDelimited(final StringBuilder sb, final String s) {
    // 8-char zero-padded hex length prefix, allocation-lean (no String.format on the hot path).
    final String hexLength = Integer.toHexString(s.length());
    sb.append(HEX_ZEROS, 0, 8 - hexLength.length());
    sb.append(hexLength);
    sb.append(s);
  }

  private static void appendContextValue(final StringBuilder sb, final Object v) {
    if (v instanceof Boolean) {
      sb.append((char) CTX_TAG_BOOL);
      appendLengthDelimited(sb, v.toString());
    } else if (v instanceof Long) {
      sb.append((char) CTX_TAG_LONG);
      appendLengthDelimited(sb, v.toString());
    } else if (v instanceof Integer) {
      sb.append((char) CTX_TAG_INT);
      appendLengthDelimited(sb, v.toString());
    } else if (v instanceof Float) {
      sb.append((char) CTX_TAG_FLOAT);
      appendLengthDelimited(sb, v.toString());
    } else if (v instanceof Double) {
      sb.append((char) CTX_TAG_DOUBLE);
      appendLengthDelimited(sb, v.toString());
    } else if (v instanceof String) {
      sb.append((char) CTX_TAG_STRING);
      appendLengthDelimited(sb, (String) v);
    } else {
      sb.append((char) CTX_TAG_OTHER);
      appendLengthDelimited(sb, v == null ? "" : v.toString());
    }
  }

  static class EvalBucket {
    long count;
    long firstEvalMs;
    long lastEvalMs;
    boolean runtimeDefaultUsed;
    String flagKey;
    String variant;
    String allocationKey;
    String targetingKey;
    String errorMessage;
    Map<String, Object> prunedAttrs;
    // Identical for every evaluation in the bucket, because the features key is a bucket dimension.
    Map<String, Object> features;
    // Consent to emit raw PII. For full-tier buckets this is uniform (consent is a FullKey
    // dimension) and the AND-fold on merge is defensive. For degraded-tier buckets consent is NOT
    // a key dimension — mixed-consent events merge here — so the AND-fold produces false whenever
    // any consent-off event lands in the bucket. That's benign because the degraded wire path
    // drops the targeting key and context regardless of consent, so this field has no downstream
    // effect for degraded rows.
    boolean observeFullEvaluationData;

    EvalBucket(
        final String flagKey,
        final String variant,
        final String allocationKey,
        final String targetingKey,
        final String errorMessage,
        final long evalTimeMs,
        final boolean runtimeDefaultUsed,
        final Map<String, Object> prunedAttrs,
        final boolean observeFullEvaluationData,
        final Map<String, Object> features
    ) {
      this.flagKey = flagKey;
      this.variant = variant;
      this.allocationKey = allocationKey;
      this.targetingKey = targetingKey;
      this.errorMessage = errorMessage;
      this.firstEvalMs = evalTimeMs;
      this.lastEvalMs = evalTimeMs;
      this.count = 1;
      this.runtimeDefaultUsed = runtimeDefaultUsed;
      this.prunedAttrs = prunedAttrs;
      this.observeFullEvaluationData = observeFullEvaluationData;
      this.features = features;
    }

    int prunedContextFieldCount() {
      return prunedAttrs == null ? 0 : prunedAttrs.size();
    }

    void merge(final long evalTimeMs, final boolean isDefault) {
      count++;
      if (evalTimeMs < firstEvalMs) {
        firstEvalMs = evalTimeMs;
      }
      if (evalTimeMs > lastEvalMs) {
        lastEvalMs = evalTimeMs;
      }
      if (isDefault) {
        runtimeDefaultUsed = true;
      }
    }
  }

  static final class FullKey {
    private final String flagKey;
    private final String variant;
    private final String allocationKey;
    private final boolean runtimeDefaultUsed;
    private final String errorMessage;
    private final String targetingKey;
    private final String contextKey;
    // Part of the key so consent-on and consent-off evaluations never share a bucket. The
    // serializer branches on this to hash the targeting key and drop the context, so events with
    // different consent produce different wire rows and belong in different buckets.
    private final boolean observeFullEvaluationData;
    private final String featuresKey;

    FullKey(
        final String flagKey,
        final String variant,
        final String allocationKey,
        final boolean runtimeDefaultUsed,
        final String errorMessage,
        final String targetingKey,
        final String contextKey,
        final boolean observeFullEvaluationData,
        final String featuresKey
    ) {
      this.flagKey = flagKey;
      this.variant = variant;
      this.allocationKey = allocationKey;
      this.runtimeDefaultUsed = runtimeDefaultUsed;
      this.errorMessage = errorMessage;
      this.targetingKey = targetingKey;
      this.contextKey = contextKey;
      this.observeFullEvaluationData = observeFullEvaluationData;
      this.featuresKey = featuresKey;
    }

    @Override
    public boolean equals(final Object o) {
      if (this == o) {
        return true;
      }
      if (!(o instanceof FullKey)) {
        return false;
      }
      final FullKey fullKey = (FullKey) o;
      return runtimeDefaultUsed == fullKey.runtimeDefaultUsed
          && observeFullEvaluationData == fullKey.observeFullEvaluationData
          && Objects.equals(flagKey, fullKey.flagKey)
          && Objects.equals(variant, fullKey.variant)
          && Objects.equals(allocationKey, fullKey.allocationKey)
          && Objects.equals(errorMessage, fullKey.errorMessage)
          && Objects.equals(targetingKey, fullKey.targetingKey)
          && Objects.equals(contextKey, fullKey.contextKey)
          && Objects.equals(featuresKey, fullKey.featuresKey);
    }

    @Override
    public int hashCode() {
      // HashingUtils avoids the Object[] allocation and boolean boxing that Objects.hash performs
      // on this hot bucket-lookup path.
      int result = hash(flagKey, variant, allocationKey);
      result = addToHash(result, runtimeDefaultUsed);
      result = addToHash(result, errorMessage);
      result = addToHash(result, targetingKey);
      result = addToHash(result, contextKey);
      result = addToHash(result, observeFullEvaluationData);
      return addToHash(result, featuresKey);
    }
  }

  static final class DegradedKey {
    // Unlike FullKey, consent is NOT a bucket dimension here: the wire serializer for degraded rows
    // (FlagEvaluationPayloads.FlagEvaluationEvent.fromBucket with isFullTier=false) drops the
    // targeting key and context unconditionally, so two degraded buckets differing only in consent
    // would emit byte-identical JSON with evaluation_count split — halving effective DEGRADED_CAP
    // for zero wire fidelity. Mixed-consent events merge into one bucket; the AND-fold on
    // EvalBucket.observeFullEvaluationData still runs but has no downstream effect for degraded
    // rows.
    private final String flagKey;
    private final String variant;
    private final String allocationKey;
    private final boolean runtimeDefaultUsed;
    private final String errorMessage;
    private final String featuresKey;

    DegradedKey(
        final String flagKey,
        final String variant,
        final String allocationKey,
        final boolean runtimeDefaultUsed,
        final String errorMessage,
        final String featuresKey
    ) {
      this.flagKey = flagKey;
      this.variant = variant;
      this.allocationKey = allocationKey;
      this.runtimeDefaultUsed = runtimeDefaultUsed;
      this.errorMessage = errorMessage;
      this.featuresKey = featuresKey;
    }

    @Override
    public boolean equals(final Object o) {
      if (this == o) {
        return true;
      }
      if (!(o instanceof DegradedKey)) {
        return false;
      }
      final DegradedKey that = (DegradedKey) o;
      return runtimeDefaultUsed == that.runtimeDefaultUsed
          && Objects.equals(flagKey, that.flagKey)
          && Objects.equals(variant, that.variant)
          && Objects.equals(allocationKey, that.allocationKey)
          && Objects.equals(errorMessage, that.errorMessage)
          && Objects.equals(featuresKey, that.featuresKey);
    }

    @Override
    public int hashCode() {
      // HashingUtils avoids the Object[] allocation and boolean boxing that Objects.hash performs
      // on this hot bucket-lookup path.
      int result = hash(flagKey, variant, allocationKey);
      result = addToHash(result, runtimeDefaultUsed);
      result = addToHash(result, errorMessage);
      return addToHash(result, featuresKey);
    }
  }

  static class AggregatedState {
    final Map<FullKey, EvalBucket> fullTier;
    final Map<DegradedKey, EvalBucket> degradedTier;
    final long droppedDegradedOverflow;

    AggregatedState(
        final Map<FullKey, EvalBucket> fullTier,
        final Map<DegradedKey, EvalBucket> degradedTier,
        final long droppedDegradedOverflow
    ) {
      this.fullTier = fullTier;
      this.degradedTier = degradedTier;
      this.droppedDegradedOverflow = droppedDegradedOverflow;
    }
  }
}
