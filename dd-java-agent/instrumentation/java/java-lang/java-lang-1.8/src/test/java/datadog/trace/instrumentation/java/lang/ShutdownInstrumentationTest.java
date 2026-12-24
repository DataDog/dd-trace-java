package datadog.trace.instrumentation.java.lang;

import static datadog.trace.agent.tooling.InstrumenterModule.TargetSystem.CIVISIBILITY;
import static datadog.trace.agent.tooling.InstrumenterModule.TargetSystem.TRACING;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.agent.tooling.InstrumenterModule.TargetSystem;
import java.util.EnumSet;
import org.junit.jupiter.api.Test;

class ShutdownInstrumentationTest {
  private final ShutdownInstrumentation instrumentation = new ShutdownInstrumentation();

  @Test
  void shutsDownCiVisibilityWithoutApmTracing() {
    assertTrue(instrumentation.isApplicable(EnumSet.of(CIVISIBILITY)));
  }

  @Test
  void preservesTracingShutdown() {
    assertTrue(instrumentation.isApplicable(EnumSet.of(TRACING)));
    assertTrue(instrumentation.isApplicable(EnumSet.of(TRACING, CIVISIBILITY)));
    assertFalse(instrumentation.isApplicable(EnumSet.noneOf(TargetSystem.class)));
  }
}
