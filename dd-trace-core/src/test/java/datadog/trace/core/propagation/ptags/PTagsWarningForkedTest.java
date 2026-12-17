package datadog.trace.core.propagation.ptags;

import static datadog.trace.api.sampling.PrioritySampling.UNSET;
import static datadog.trace.core.propagation.PropagationTags.HeaderType.DATADOG;
import static datadog.trace.core.propagation.PropagationTags.HeaderType.W3C;
import static datadog.trace.core.propagation.PropagationTags.factory;
import static java.util.Collections.emptyMap;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import datadog.trace.core.propagation.PropagationTags;
import datadog.trace.core.propagation.PropagationTags.HeaderType;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

class PTagsWarningForkedTest {
  @Test
  void w3cWarningNamesRejectedTag() {
    assertWarning(
        W3CPTagsCodec.class, W3C, "dd=t.tid:65d75f1600000000;t.dm:1;s:0", 31, "t.dm", emptyMap());
  }

  @Test
  void datadogWarningNamesRejectedTag() {
    assertWarning(
        DatadogPTagsCodec.class,
        DATADOG,
        "_dd.p.dm=1",
        9,
        "_dd.p.dm",
        singletonMap("_dd.propagation_error", "decoding_error"));
  }

  private static void assertWarning(
      Class<?> codec,
      HeaderType headerType,
      String header,
      int valueIndex,
      String tagName,
      Map<String, String> expectedTags) {
    Logger logger = (Logger) LoggerFactory.getLogger(codec);
    Level previousLevel = logger.getLevel();
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    logger.addAppender(appender);
    logger.setLevel(Level.WARN);
    try {
      PropagationTags tags = factory().fromHeaderValue(headerType, header);

      assertEquals(expectedTags, tags.createTagMap());
      assertNull(tags.headerValue(DATADOG));
      assertNull(tags.headerValue(W3C));
      assertEquals(UNSET, tags.getSamplingPriority());
      assertNull(tags.getOrigin());
      assertEquals(0, tags.getTraceIdHighOrderBits());

      assertEquals(1, appender.list.size());
      ILoggingEvent warning = appender.list.get(0);
      assertEquals(Level.WARN, warning.getLevel());
      assertTrue(
          warning
              .getFormattedMessage()
              .startsWith(
                  "Invalid datadog tags header value: '"
                      + header
                      + "' invalid tag value at "
                      + valueIndex
                      + " for tag '"
                      + tagName
                      + "'"),
          warning::getFormattedMessage);
    } finally {
      logger.detachAppender(appender);
      logger.setLevel(previousLevel);
      appender.stop();
    }
  }
}
