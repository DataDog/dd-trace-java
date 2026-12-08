package testdog.trace.instrumentation.grpc;

import static datadog.context.Context.isCaptureEnabled;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.test.junit.utils.config.WithConfig;
import org.junit.jupiter.api.Test;
import relocated.io.grpc.internal.ManagedChannelImpl;

@WithConfig(key = "integration.grpc.enabled", value = "false")
@WithConfig(key = "integration.java_concurrent.enabled", value = "true")
class GrpcAsyncSuppressionTest extends AbstractInstrumentationTest {
  @Test
  void suppressesOnlyIdleTimerReschedulingOnRelocatedManagedChannel() {
    ManagedChannelImpl channel = new ManagedChannelImpl();
    AgentSpan parent = startSpan("test", "parent");
    try (ContextScope scope = activateSpan(parent)) {
      assertTrue(isCaptureEnabled());
      assertFalse(channel.rescheduleIdleTimer());
      assertTrue(isCaptureEnabled());
      assertTrue(channel.ordinaryMethod());
    } finally {
      parent.finish();
    }
  }
}
