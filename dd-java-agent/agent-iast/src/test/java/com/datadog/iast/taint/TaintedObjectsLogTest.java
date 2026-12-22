package com.datadog.iast.taint;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import com.datadog.iast.IastSystem;
import com.datadog.iast.model.Range;
import com.datadog.iast.model.Source;
import datadog.trace.api.iast.SourceTypes;
import datadog.trace.test.util.DDJavaSpecification;
import java.util.Iterator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class TaintedObjectsLogTest extends DDJavaSpecification {

  private static final int TEST_TAINTED_MAP_SIZE = 1 << 8;

  private boolean defaultDebug;
  private Logger logger;
  private Level defaultLevel;

  @BeforeEach
  void setup() {
    defaultDebug = IastSystem.DEBUG;
    logger = (Logger) TaintedObjects.TaintedObjectsDebugAdapter.LOGGER;
    defaultLevel = logger.getLevel();
  }

  @AfterEach
  void cleanup() {
    IastSystem.DEBUG = defaultDebug;
    logger.setLevel(defaultLevel);
  }

  @Test
  void taintedObjectsDebugLog() {
    // given
    IastSystem.DEBUG = true;
    logger.setLevel(Level.ALL);
    TaintedObjects taintedObjects = taintedObjects();
    String value = "A";

    // when
    TaintedObject tainted =
        assertDoesNotThrow(() -> taintedObjects.taint(value, noneSourceRanges(value)));

    // then
    assertNotNull(tainted);

    // when
    TaintedObject fetched = assertDoesNotThrow(() -> taintedObjects.get(value));

    // then
    assertNotNull(fetched);
  }

  @Test
  void taintedObjectsDebugLogOnRelease() {
    // given
    IastSystem.DEBUG = true;
    logger.setLevel(Level.ALL);
    TaintedObjects taintedObjects = taintedObjects();
    String obj = "A";
    taintedObjects.taint(obj, noneSourceRanges(obj));

    // when
    // then
    assertDoesNotThrow(taintedObjects::clear);
  }

  @Test
  void taintedObjectsApiCalls() {
    // given
    IastSystem.DEBUG = true;
    logger.setLevel(Level.ALL);
    TaintedObjects taintedObjects = taintedObjects();
    String obj = "A";

    // when
    taintedObjects.taint(obj, noneSourceRanges(obj));

    // then
    assertEquals(1, iteratorSize(taintedObjects.iterator()));
  }

  @Test
  void shouldNotTaintNullRanges() {
    // given
    IastSystem.DEBUG = true;
    logger.setLevel(Level.ALL);
    TaintedObjects taintedObjects = taintedObjects();
    String obj = "A";

    // when
    taintedObjects.taint(obj, null);

    // then
    assertFalse(taintedObjects.iterator().hasNext());
  }

  private static TaintedObjects taintedObjects() {
    return TaintedObjects.build(TaintedMap.build(TEST_TAINTED_MAP_SIZE));
  }

  private static Range[] noneSourceRanges(String value) {
    return Ranges.forCharSequence(value, new Source(SourceTypes.NONE, null, null));
  }

  private static int iteratorSize(Iterator<?> iterator) {
    int size = 0;
    while (iterator.hasNext()) {
      iterator.next();
      size++;
    }
    return size;
  }
}
