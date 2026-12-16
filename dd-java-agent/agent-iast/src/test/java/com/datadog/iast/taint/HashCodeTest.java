package com.datadog.iast.taint;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import datadog.trace.test.util.DDJavaSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/** Test our assumptions about identity hash codes in tested JVMs. */
class HashCodeTest extends DDJavaSpecification {

  private static final int N_HASHES = 1 << 16;

  private static final int[] HASH_CODES = genHashCodes(N_HASHES);

  @EnabledIfSystemProperty(named = "java.vm.name", matches = ".*OpenJDK.*")
  @Test
  void identityHashCodesAreAlwaysPositiveInOpenJdk() {
    for (int hashCode : HASH_CODES) {
      assertTrue(hashCode > 0, () -> "Negative identity hash code " + hashCode);
    }
  }

  @EnabledIfSystemProperty(named = "java.vm.name", matches = ".*OpenJ9.*")
  @Test
  void identityHashCanBeNegativeOnOpenJ9() {
    for (int hashCode : HASH_CODES) {
      if (hashCode < 0) {
        return;
      }
    }
    fail("Expected at least one negative identity hash code");
  }

  @Test
  void identityHashCodesAreUniformlyDistributed() {
    // setup
    int nBuckets = 64;
    double expectedPerBucket = (double) N_HASHES / nBuckets;
    double tolerance = 0.2;

    // when
    int[] nPerBucket = new int[nBuckets];
    for (int hashCode : HASH_CODES) {
      int positiveHashCode = hashCode & Integer.MAX_VALUE;
      nPerBucket[positiveHashCode % nBuckets]++;
    }

    // then
    for (int bucket = 0; bucket < nBuckets; bucket++) {
      int count = nPerBucket[bucket];
      String message = "Bucket " + bucket + " has " + count + " hash codes";
      assertTrue(count <= expectedPerBucket * (1 + tolerance), message);
      assertTrue(count >= expectedPerBucket * (1 - tolerance), message);
    }
  }

  private static int[] genHashCodes(int count) {
    int[] hashCodes = new int[count];
    for (int index = 0; index < count; index++) {
      hashCodes[index] = System.identityHashCode(Double.toString(Math.random()));
    }
    return hashCodes;
  }
}
