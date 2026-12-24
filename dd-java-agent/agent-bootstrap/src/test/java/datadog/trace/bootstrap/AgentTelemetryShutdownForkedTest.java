package datadog.trace.bootstrap;

import static java.util.Arrays.asList;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class AgentTelemetryShutdownForkedTest {
  private static List<String> shutdownOrder;
  private final Map<Field, Object> originalFields = new LinkedHashMap<>();
  private int telemetryClassLoads;

  @BeforeEach
  void configureAgentServices() throws Exception {
    shutdownOrder = new ArrayList<>();
    setAgentField(
        "AGENT_CLASSLOADER",
        new ClassLoader(null) {
          @Override
          public Class<?> loadClass(String name) throws ClassNotFoundException {
            if ("com.datadog.profiling.agent.ProfilingAgent".equals(name)) {
              return FakeProfilingAgent.class;
            }
            if ("datadog.telemetry.TelemetrySystem".equals(name)) {
              telemetryClassLoads++;
              return FakeTelemetrySystem.class;
            }
            return super.loadClass(name);
          }
        });
    setAgentField("profilingEnabled", true);
    setAgentField("telemetryEnabled", true);
    setAgentField("featureFlaggingEnabled", false);
    setAgentField("flareEnabled", false);
    setAgentField("agentlessLogSubmissionEnabled", false);
  }

  @AfterEach
  void restoreAgentServices() throws Exception {
    for (Map.Entry<Field, Object> entry : originalFields.entrySet()) {
      entry.getKey().set(null, entry.getValue());
    }
    shutdownOrder = null;
  }

  @Test
  void ciShutdownPreservesTheFinalProfilingSnapshotBeforeSessionCleanup() {
    Agent.shutdownWithoutTelemetry(true);
    assertEquals(singletonList("profiling-snapshot"), shutdownOrder);

    shutdownOrder.add("session-finished");
    Agent.shutdownTelemetry();

    assertEquals(
        asList("profiling-snapshot", "session-finished", "telemetry-drained"), shutdownOrder);
  }

  @Test
  void legacyShutdownStillDrainsTelemetryWithOtherServices() {
    Agent.shutdown(true);

    assertEquals(asList("profiling-snapshot", "telemetry-drained"), shutdownOrder);
  }

  @Test
  void disabledTelemetryDoesNotLoadTheTelemetrySystem() throws Exception {
    setAgentField("telemetryEnabled", false);
    Agent.shutdownWithoutTelemetry(true);
    Agent.shutdownTelemetry();

    assertEquals(singletonList("profiling-snapshot"), shutdownOrder);
    assertEquals(0, telemetryClassLoads);
  }

  private void setAgentField(String name, Object value) throws Exception {
    Field field = Agent.class.getDeclaredField(name);
    field.setAccessible(true);
    if (!originalFields.containsKey(field)) {
      originalFields.put(field, field.get(null));
    }
    field.set(null, value);
  }

  public static final class FakeProfilingAgent {
    public static void shutdown(boolean snapshot) {
      shutdownOrder.add(snapshot ? "profiling-snapshot" : "profiling-without-snapshot");
    }
  }

  public static final class FakeTelemetrySystem {
    public static void stop() {
      shutdownOrder.add("telemetry-drained");
    }
  }
}
