package com.datadog.iast.taint;

import static datadog.trace.api.iast.SourceTypes.REQUEST_HEADER_NAME;
import static datadog.trace.api.iast.VulnerabilityMarks.NOT_MARKED;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.Appender;
import com.datadog.iast.model.Range;
import com.datadog.iast.model.Source;
import datadog.trace.api.Config;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.tabletest.junit.TableTest;

class TaintedObjectTest {

  private static final String NULL_RANGE = "null";

  @Test
  void taintedObjectsNeverGoOverTheLimit() {
    // given
    int max = Config.get().getIastMaxRangeCount();
    Range[] ranges = new Range[max + 2];
    for (int index = 0; index < ranges.length; index++) {
      ranges[index] = new Range(index, 1, new Source(REQUEST_HEADER_NAME, "a", "b"), NOT_MARKED);
    }

    // when
    TaintedObject tainted = new TaintedObject("test", ranges);

    // then
    assertTrue(ranges.length > max);
    assertEquals(max, tainted.getRanges().length);
    String description = tainted.toString();
    assertTrue(description.contains(tainted.getRanges().length + " ranges"), description);
  }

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
    TaintedObject taintedObject =
        new TaintedObject(
            toTaint, Ranges.forCharSequence(toTaint, new Source((byte) 1, "a", "b"), NOT_MARKED));
    // TaintedObject.LOGGER is private, logback returns the same instance for the class name
    Logger logger = (Logger) LoggerFactory.getLogger(TaintedObject.class);
    @SuppressWarnings("unchecked")
    Appender<ILoggingEvent> appender = mock(Appender.class);
    logger.addAppender(appender);
    try {
      // when
      assertDoesNotThrow(() -> taintedObject.setRanges(toRanges(ranges)));

      // then
      if (taint) {
        assertEquals(ranges.size(), taintedObject.getRanges().length);
        verify(appender, never()).doAppend(any());
      } else {
        assertEquals(1, taintedObject.getRanges().length);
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
