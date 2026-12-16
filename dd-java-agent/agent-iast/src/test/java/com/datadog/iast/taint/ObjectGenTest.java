package com.datadog.iast.taint;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ObjectGenTest {

  private static final int CAPACITY = 128;

  private final ObjectGen objectGen = new ObjectGen(CAPACITY);

  @Test
  void genBucket() {
    // given
    int nObjects = 5;

    // when
    List<Object> objects = objectGen.genBucket(nObjects, ObjectGen.TRUE);

    // then
    assertBucket(objects, nObjects);
  }

  @Test
  void genBuckets() {
    // given
    int nBuckets = 10;
    int nObjects = 5;

    // when
    List<List<Object>> buckets = objectGen.genBuckets(nBuckets, nObjects);

    // then
    assertEquals(nBuckets, buckets.size());
    for (List<Object> objects : buckets) {
      assertBucket(objects, nObjects);
    }

    // when: again
    buckets = objectGen.genBuckets(nBuckets, nObjects);

    // then
    assertEquals(nBuckets, buckets.size());
    for (List<Object> objects : buckets) {
      assertBucket(objects, nObjects);
    }
  }

  /** Checks that {@code objects} holds {@code nObjects} distinct objects of the same bucket. */
  private static void assertBucket(List<Object> objects, int nObjects) {
    assertEquals(nObjects, objects.size());
    assertEquals(nObjects, new HashSet<>(objects).size());
    Set<Integer> bucketIndexes = new HashSet<>();
    for (Object object : objects) {
      bucketIndexes.add((System.identityHashCode(object) & Integer.MAX_VALUE) % CAPACITY);
    }
    assertEquals(1, bucketIndexes.size());
  }
}
