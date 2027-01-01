package com.datadog.iast.taint;

import static com.datadog.iast.taint.TaintedMap.POSITIVE_MASK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntPredicate;
import java.util.function.Supplier;

/**
 * Generate objects to test {@link TaintedMap}.
 */
public class ObjectGen {
  /**
   * Accepts every bucket.
   */
  public static final IntPredicate TRUE = bucket -> true;
  private final int capacity;
  private final Map<Integer, List<Object>> pool;
  private final Supplier<Object> factory;

  public ObjectGen(int capacity) {
    this(capacity, Object::new);
  }

  public ObjectGen(int capacity, Supplier<Object> factory) {
    assertEquals(0, capacity & (capacity - 1), "capacity must be a power of 2");
    this.capacity = capacity;
    this.pool = new HashMap<>(capacity);
    for (int bucket = 0; bucket < capacity; bucket++) {
      this.pool.put(bucket, new ArrayList<>());
    }
    this.factory = factory;
  }

  public List<List<Object>> genBuckets(int nBuckets, int nObjects) {
    return genBuckets(nBuckets, nObjects, TRUE);
  }

  /**
   * Generates {@code nBuckets} lists of {@code nObjects} objects, each list in its own bucket.
   */
  public List<List<Object>> genBuckets(int nBuckets, int nObjects, IntPredicate isValid) {
    assertTrue(nBuckets > 0);
    assertTrue(nObjects > 0);
    Set<Integer> excludedBuckets = new HashSet<>();
    List<List<Object>> buckets = new ArrayList<>(nBuckets);
    for (int index = 0; index < nBuckets; index++) {
      List<Object> bucket = genBucket(nObjects, candidate -> isValid.test(candidate)
          && !excludedBuckets.contains(candidate));
      excludedBuckets.add(getIndex(bucket.get(0)));
      buckets.add(bucket);
    }
    return buckets;
  }

  /**
   * Generates {@code nObjects} objects falling in the same valid bucket.
   */
  public List<Object> genBucket(int nObjects, IntPredicate isValid) {
    assertTrue(nObjects > 0);
    while (true) {
      for (int bucket = 0; bucket < capacity; bucket++) {
        if (!isValid.test(bucket)) {
          continue;
        }
        List<Object> objects = pool.get(bucket);
        if (objects.size() >= nObjects) {
          List<Object> result = new ArrayList<>(objects.subList(0, nObjects));
          pool.put(bucket, new ArrayList<>(objects.subList(nObjects, objects.size())));
          return result;
        }
      }
      for (int index = 0; index < capacity; index++) {
        genObject();
      }
    }
  }

  /**
   * Generates {@code nObjects} objects falling in valid buckets.
   */
  public List<Object> genObjects(int nObjects, IntPredicate isValid) {
    List<Object> result = new ArrayList<>(nObjects);
    while (result.size() < nObjects) {
      Object object = factory.get();
      int bucket = getIndex(object);
      if (isValid.test(bucket)) {
        result.add(object);
      } else {
        pool.get(bucket).add(object);
      }
    }
    return result;
  }

  /**
   * Generates an object into the pool and returns its bucket.
   */
  public int genObject() {
    Object object = factory.get();
    int bucket = getIndex(object);
    pool.get(bucket).add(object);
    return bucket;
  }

  public int getIndex(Object object) {
    return getIndex(capacity, object);
  }

  public int getIndex(int capacity, Object object) {
    int positiveHashCode = System.identityHashCode(object) & POSITIVE_MASK;
    return positiveHashCode & (capacity - 1);
  }
}
