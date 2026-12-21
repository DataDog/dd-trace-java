package datadog.metrics.impl.statsd;

import static datadog.trace.api.config.GeneralConfig.DOGSTATSD_START_DELAY;
import static datadog.trace.api.config.GeneralConfig.DOGSTATSD_URL;
import static datadog.trace.test.junit.utils.config.WithConfigExtension.injectSysConfig;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.timgroup.statsd.InvalidMessageException;
import com.timgroup.statsd.NoOpDirectStatsDClient;
import datadog.trace.api.Config;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.io.IOException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

@ExtendWith(WithConfigExtension.class)
class DDAgentStatsDConnectionTest {

  @ParameterizedTest
  @ValueSource(
      strings = {
        "unix:///tmp/private-dogstatsd%20socket",
        "udp://private-dogstatsd.example:9125",
        "http://private-dogstatsd.example:9125"
      })
  void urlEndpointAndExceptionDetailsAreHiddenInLogs(String url) {
    injectSysConfig(DOGSTATSD_START_DELAY, "0");
    injectSysConfig(DOGSTATSD_URL, url);
    String endpoint = Config.get().getJmxFetchStatsdHost().replace("unix://", "");
    Logger logger = (Logger) LoggerFactory.getLogger(DDAgentStatsDConnection.class);
    Level previousLevel = logger.getLevel();
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    logger.addAppender(appender);
    logger.setLevel(Level.DEBUG);
    try {
      DDAgentStatsDConnection connection =
          new DDAgentStatsDConnection(
              Config.get().getJmxFetchStatsdHost(),
              Config.get().getJmxFetchStatsdPort(),
              null,
              false);
      connection.discoverConnectionSettings();
      connection.handle(new IOException("Cannot write to " + endpoint, new IOException(endpoint)));
      connection.statsd =
          new NoOpDirectStatsDClient() {
            @Override
            public void close() {
              throw new IllegalStateException(endpoint);
            }
          };
      connection.acquire();
      connection.release();

      if (url.startsWith("unix://")) {
        assertEquals(Integer.valueOf(0), connection.port);
      }
      assertEquals(1, connection.getErrorCount());
      assertTrue(
          appender.list.stream()
              .anyMatch(event ->
                  event.getFormattedMessage().contains("IOException in StatsD client - <hidden>")));
      assertTrue(
          appender.list.stream()
              .anyMatch(event ->
                  event
                      .getFormattedMessage()
                      .contains("Problem closing StatsD client - <hidden>")));
      for (ILoggingEvent event : appender.list) {
        assertFalse(event.getFormattedMessage().contains("private-dogstatsd"));
        assertNull(event.getThrowableProxy());
      }
    } finally {
      logger.setLevel(previousLevel);
      logger.detachAppender(appender);
      appender.stop();
    }
  }

  @Test
  void legacyEndpointErrorsKeepTheirDetails() {
    Logger logger = (Logger) LoggerFactory.getLogger(DDAgentStatsDConnection.class);
    Level previousLevel = logger.getLevel();
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    logger.addAppender(appender);
    logger.setLevel(Level.DEBUG);
    try {
      DDAgentStatsDConnection connection =
          new DDAgentStatsDConnection("legacy-host", 8125, null, false);
      connection.handle(new IOException("failure detail"));

      ILoggingEvent event = appender.list.get(0);
      assertTrue(event.getFormattedMessage().contains("legacy-host:8125"));
      assertNotNull(event.getThrowableProxy());
      assertEquals("failure detail", event.getThrowableProxy().getMessage());
    } finally {
      logger.setLevel(previousLevel);
      logger.detachAppender(appender);
      appender.stop();
    }
  }

  @Test
  void connectRetryDelayDoublesUpToSixtySecondsAndNeverStops() {
    assertEquals(10, DDAgentStatsDConnection.connectRetryDelaySeconds(1));
    assertEquals(20, DDAgentStatsDConnection.connectRetryDelaySeconds(2));
    assertEquals(40, DDAgentStatsDConnection.connectRetryDelaySeconds(3));
    assertEquals(60, DDAgentStatsDConnection.connectRetryDelaySeconds(4));
    assertEquals(60, DDAgentStatsDConnection.connectRetryDelaySeconds(1_000));
    assertEquals(60, DDAgentStatsDConnection.connectRetryDelaySeconds(Integer.MAX_VALUE));
  }

  @Test
  void namedPipeConnectionUsesPortZero() {
    DDAgentStatsDConnection connection =
        new DDAgentStatsDConnection(null, null, "dogstatsd", false);

    connection.discoverConnectionSettings();

    assertEquals(Integer.valueOf(0), connection.port);
  }

  @Test
  void unixHostWithoutPortUsesSocket() {
    DDAgentStatsDConnection connection =
        new DDAgentStatsDConnection("unix:///var/run/datadog/dsd/dsd.socket", null, null, false);

    connection.discoverConnectionSettings();

    assertEquals(Integer.valueOf(0), connection.port);
  }

  @Test
  void udpHostWithoutPortUsesDefaultPort() {
    DDAgentStatsDConnection connection = new DDAgentStatsDConnection("10.0.0.8", null, null, false);

    connection.discoverConnectionSettings();

    assertEquals(
        Integer.valueOf(DDAgentStatsDClientManager.getDefaultStatsDPort()), connection.port);
    assertTrue(connection.port > 0);
  }

  @Test
  void writeErrorsAboutFifteenSecondsApartRecreateAfterThirtySeconds() {
    DDAgentStatsDConnection.WriteFailureStreak streak =
        new DDAgentStatsDConnection.WriteFailureStreak();

    assertFalse(streak.recordError(0));
    assertFalse(streak.recordError(15_000));
    assertTrue(streak.recordError(30_000));

    // the streak starts over after a recreate
    assertFalse(streak.recordError(45_000));
    assertFalse(streak.recordError(60_000));
    assertTrue(streak.recordError(75_000));
  }

  @Test
  void onlyIOExceptionsCountTowardsARecreate() {
    DDAgentStatsDConnection.WriteFailureStreak streak =
        new DDAgentStatsDConnection.WriteFailureStreak();
    Exception tooLong = new InvalidMessageException("Message too long", "metric");

    assertFalse(streak.recordError(tooLong, 0));
    assertFalse(streak.recordError(tooLong, 15_000));
    assertFalse(streak.recordError(tooLong, 30_000));

    IOException writeFailed = new IOException("The pipe is being closed");
    assertFalse(streak.recordError(writeFailed, 45_000));
    assertFalse(streak.recordError(writeFailed, 60_000));
    assertTrue(streak.recordError(writeFailed, 75_000));
  }

  @Test
  void isolatedWriteErrorsDoNotRecreate() {
    DDAgentStatsDConnection.WriteFailureStreak streak =
        new DDAgentStatsDConnection.WriteFailureStreak();

    assertFalse(streak.recordError(0));
    assertFalse(streak.recordError(30_000));
  }

  @Test
  void briefBurstOfWriteErrorsDoesNotRecreate() {
    DDAgentStatsDConnection.WriteFailureStreak streak =
        new DDAgentStatsDConnection.WriteFailureStreak();

    for (long now = 0; now < 29_000; now += 100) {
      assertFalse(streak.recordError(now));
    }
  }

  @Test
  void gapOfMoreThanSixtySecondsStartsANewStreak() {
    DDAgentStatsDConnection.WriteFailureStreak streak =
        new DDAgentStatsDConnection.WriteFailureStreak();

    assertFalse(streak.recordError(0));
    assertFalse(streak.recordError(15_000));
    assertFalse(streak.recordError(75_001));
    assertFalse(streak.recordError(90_000));
    assertTrue(streak.recordError(105_001));
  }
}
