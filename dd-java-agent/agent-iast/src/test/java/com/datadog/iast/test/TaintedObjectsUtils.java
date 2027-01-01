package com.datadog.iast.test;

import com.datadog.iast.taint.TaintedMap;
import com.datadog.iast.taint.TaintedObjects;

/**
 * Builds {@link TaintedObjects} instances sized for tests.
 */
public final class TaintedObjectsUtils {
  private static final int TEST_TAINTED_MAP_SIZE = 1 << 8;

  private TaintedObjectsUtils() {
  }

  public static TaintedObjects taintedObjects() {
    return TaintedObjects.build(TaintedMap.build(TEST_TAINTED_MAP_SIZE));
  }

  public static TaintedObjects noOpTaintedObjects() {
    return TaintedObjects.build(TaintedMap.NoOp.INSTANCE);
  }
}
