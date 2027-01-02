package datadog.communication.ddagent;

import static datadog.communication.ddagent.AgentShutdown.Phase.PRODUCERS;
import static datadog.communication.ddagent.AgentShutdown.Phase.RESOURCES;
import static datadog.communication.ddagent.AgentShutdown.Phase.TELEMETRY;
import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class AgentShutdownTest {
  private final AgentShutdown shutdown = new AgentShutdown();
  private final List<String> events = new ArrayList<>();

  @Test
  void drainsOnceAfterProducersAndBeforeResourceCleanup() {
    shutdown.register(RESOURCES, () -> events.add("release"));
    shutdown.register(TELEMETRY, () -> events.add("drain"));
    shutdown.register(PRODUCERS, () -> events.add("first"));
    shutdown.register(PRODUCERS, shutdown::run);
    shutdown.register(PRODUCERS, () -> events.add("second"));

    shutdown.run();
    shutdown.run();

    assertEquals(asList("first", "second", "drain", "release"), events);
  }

  @Test
  void continuesAfterFailuresInEachPhase() {
    shutdown.register(PRODUCERS, AgentShutdownTest::fail);
    shutdown.register(PRODUCERS, () -> events.add("produce"));
    shutdown.register(TELEMETRY, AgentShutdownTest::fail);
    shutdown.register(RESOURCES, () -> events.add("release"));

    shutdown.run();

    assertEquals(asList("produce", "release"), events);
  }

  private static void fail() {
    throw new IllegalStateException("failed to stop");
  }

  @Test
  void acceptsTelemetryDuringProducerShutdown() {
    shutdown.register(PRODUCERS, () -> shutdown.register(TELEMETRY, () -> events.add("drain")));
    shutdown.register(PRODUCERS, () -> events.add("produce"));

    shutdown.run();

    assertEquals(asList("produce", "drain"), events);
  }

  @Test
  void closesLateComponentsImmediately() {
    shutdown.run();
    shutdown.register(TELEMETRY, () -> events.add("drain"));

    assertEquals(asList("drain"), events);
  }
}
