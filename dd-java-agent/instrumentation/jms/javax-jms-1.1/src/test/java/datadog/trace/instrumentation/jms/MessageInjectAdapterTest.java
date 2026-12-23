package datadog.trace.instrumentation.jms;

import static datadog.trace.api.telemetry.LogCollector.EXCLUDE_TELEMETRY;
import static datadog.trace.instrumentation.jms.MessageInjectAdapter.SETTER;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import datadog.trace.bootstrap.instrumentation.jms.MessageProducerState;
import datadog.trace.bootstrap.instrumentation.jms.SessionState;
import javax.jms.JMSException;
import javax.jms.MessageFormatException;
import javax.jms.Session;
import org.apache.activemq.command.ActiveMQTextMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

class MessageInjectAdapterTest {
  private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
  private final Logger logger = (Logger) LoggerFactory.getLogger(MessageInjectAdapter.class);
  private Level loggerLevel;

  @BeforeEach
  void captureLogs() {
    loggerLevel = logger.getLevel();
    logger.setLevel(Level.DEBUG);
    logged.start();
    logger.addAppender(logged);
  }

  @AfterEach
  void restoreLogs() {
    logger.detachAppender(logged);
    logger.setLevel(loggerLevel);
  }

  @Test
  void readOnlyMessageIsNotReportedToTelemetry() {
    ActiveMQTextMessage message = new ActiveMQTextMessage();
    message.setReadOnlyProperties(true);
    MessageProducerState producerState =
        new MessageProducerState(
            new SessionState(Session.AUTO_ACKNOWLEDGE, true), "Produced for Queue test", false);

    SETTER.set(message, "x-datadog-trace-id", "1");
    SETTER.injectTimeInQueue(message, producerState);

    assertEquals(2, logged.list.size());
    for (ILoggingEvent event : logged.list) {
      assertEquals(EXCLUDE_TELEMETRY, event.getMarker());
    }
  }

  @Test
  void otherFailuresAreStillReportedToTelemetry() {
    ActiveMQTextMessage message =
        new ActiveMQTextMessage() {
          @Override
          public void setStringProperty(String name, String value) throws JMSException {
            throw new MessageFormatException("rejected");
          }
        };

    SETTER.set(message, "x-datadog-trace-id", "1");

    assertEquals(1, logged.list.size());
    assertNull(logged.list.get(0).getMarker());
  }
}
