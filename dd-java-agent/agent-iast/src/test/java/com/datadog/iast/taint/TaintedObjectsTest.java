package com.datadog.iast.taint;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.Appender;
import com.datadog.iast.model.Range;
import com.datadog.iast.model.Source;
import java.util.List;
import java.util.UUID;
import org.tabletest.junit.TableTest;

class TaintedObjectsTest {

  private static final String NULL_RANGE = "null";

  /**
   * {@code ranges} lists the source origin of each range, {@code null} stands for a null range and
   * a blank cell for a null array.
   */
  @TableTest({
    "scenario               | ranges    | taint",
    "null ranges            |           | false",
    "empty ranges           | []        | true ",
    "ranges with null entry | [1, null] | false",
    "valid ranges           | [1, 2]    | true "
  })
  void objectsAreNotTaintedIfNullRangesAreProvided(List<String> ranges, boolean taint) {
    // setup
    String toTaint = UUID.randomUUID().toString();
    TaintedObjects taintedObjects = TaintedObjects.build(TaintedMap.build(8));
    Logger logger = (Logger) TaintedObjects.LOGGER;
    @SuppressWarnings("unchecked")
    Appender<ILoggingEvent> appender = mock(Appender.class);
    logger.addAppender(appender);
    try {
      // when
      assertDoesNotThrow(() -> taintedObjects.taint(toTaint, toRanges(ranges)));

      // then
      if (taint) {
        assertNotNull(taintedObjects.get(toTaint));
        verify(appender, never()).doAppend(any());
      } else {
        assertNull(taintedObjects.get(toTaint));
        verify(appender).doAppend(any());
      }
    } finally {
      // cleanup
      logger.detachAppender(appender);
    }
  }

  private static Range[] toRanges(List<String> origins) {
    if (origins == null) {
      return null;
    }
    Range[] ranges = new Range[origins.size()];
    for (int index = 0; index < ranges.length; index++) {
      String origin = origins.get(index);
      ranges[index] =
          NULL_RANGE.equals(origin)
              ? null
              : new Range(0, 10, new Source(Byte.parseByte(origin), "a", "b"), 1);
    }
    return ranges;
  }
}
