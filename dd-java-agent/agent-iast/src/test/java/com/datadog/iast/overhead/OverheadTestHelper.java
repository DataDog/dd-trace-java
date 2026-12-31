package com.datadog.iast.overhead;

import static datadog.trace.api.iast.VulnerabilityTypes.STRINGS;
import java.util.concurrent.atomic.AtomicIntegerArray;

/**
 * Shared helpers for overhead tests.
 */
final class OverheadTestHelper {
  private OverheadTestHelper() {
  }

  /**
   * Returns per-vulnerability-type counters, as stored in the overhead maps.
   */
  static AtomicIntegerArray newCounters() {
    return new AtomicIntegerArray(STRINGS.length);
  }

  /**
   * Returns a per-vulnerability-type snapshot array, as stored in the copy map.
   */
  static int[] newCopy() {
    return new int[STRINGS.length];
  }
}
