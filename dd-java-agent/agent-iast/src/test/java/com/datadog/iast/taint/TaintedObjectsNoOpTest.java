package com.datadog.iast.taint;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.datadog.iast.model.Source;
import org.junit.jupiter.api.Test;

class TaintedObjectsNoOpTest {

  @Test
  void noOpImplementation() {
    // setup
    TaintedObjects instance = TaintedObjects.NoOp.INSTANCE;
    String toTaint = "test";

    // when
    TaintedObject tainted =
        instance.taint(
            toTaint, Ranges.forCharSequence(toTaint, new Source((byte) 0, "test", "test")));

    // then
    assertNull(tainted);
    assertNull(instance.get(toTaint));
    assertEquals(0, instance.count());
    // Groovy size() on an Iterable counts the iterated elements
    assertFalse(instance.iterator().hasNext());

    // when
    // then
    assertDoesNotThrow(instance::clear);
  }
}
