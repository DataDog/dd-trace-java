package datadog.metrics.impl.statsd;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.timgroup.statsd.InvalidMessageException;
import java.io.IOException;
import org.junit.jupiter.api.Test;

class DDAgentStatsDConnectionTest {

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
