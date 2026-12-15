package datadog.trace.instrumentation.junit5.execution;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.api.DisableTestTrace;
import java.lang.reflect.Proxy;
import org.junit.jupiter.api.Test;
import org.junit.platform.engine.TestDescriptor;
import org.junit.platform.engine.UniqueId;
import org.junit.platform.engine.support.descriptor.AbstractTestDescriptor;
import org.junit.platform.engine.support.hierarchical.HierarchicalTestExecutorService;

@DisableTestTrace(reason = "avoid self-tracing")
class TestTaskHandleForkedTest {

  private static final HierarchicalTestExecutorService.TestTask DUMMY_TASK =
      (HierarchicalTestExecutorService.TestTask)
          Proxy.newProxyInstance(
              HierarchicalTestExecutorService.TestTask.class.getClassLoader(),
              new Class<?>[] {HierarchicalTestExecutorService.TestTask.class},
              (proxy, method, args) -> null);

  @Test
  void probesLazilyOnlyWhenTaskContextAbsentAndReturnsNullOnFailure() {
    // Platform 1.3.1+: NodeTestTaskContext present -> fast path without probing legacy setters
    TestTaskHandle modernHandle = new TestTaskHandle(DUMMY_TASK, new Object());
    assertTrue(modernHandle.canCreateRetryTask());
    assertFalse(TestTaskHandle.isLegacyProbeExecuted());

    // Platform 1.3.0 fallback: absent taskContext triggers lazy probe once
    TestTaskHandle legacyHandle = new TestTaskHandle(DUMMY_TASK, null);
    assertTrue(legacyHandle.canCreateRetryTask());
    assertTrue(TestTaskHandle.isLegacyProbeExecuted());

    // Non-NodeTestTask fails reflective field write and returns null instead of throwing
    TestDescriptor descriptor =
        new AbstractTestDescriptor(UniqueId.forEngine("custom").append("method", "t"), "t") {
          @Override
          public Type getType() {
            return Type.TEST;
          }
        };
    assertNull(legacyHandle.createRetryTask(descriptor, null));
  }
}
