package datadog.trace.instrumentation.junit5.execution;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.api.DisableTestTrace;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.platform.engine.TestDescriptor;
import org.junit.platform.engine.UniqueId;
import org.junit.platform.engine.support.descriptor.AbstractTestDescriptor;
import org.junit.platform.engine.support.hierarchical.HierarchicalTestExecutorService;
import org.junit.platform.engine.support.hierarchical.Node;
import org.junit.platform.engine.support.hierarchical.ResourceLock;

@DisableTestTrace(reason = "avoid self-tracing")
class TestTaskHandleForkedTest {

  private static final HierarchicalTestExecutorService.TestTask DUMMY_TASK =
      new HierarchicalTestExecutorService.TestTask() {
        @Override
        public Node.ExecutionMode getExecutionMode() {
          return Node.ExecutionMode.SAME_THREAD;
        }

        @Override
        public ResourceLock getResourceLock() {
          return null;
        }

        @Override
        public void execute() {}
      };

  @BeforeEach
  void setUp() {
    TestTaskHandle.resetLegacyProbeForTesting();
  }

  @AfterEach
  void tearDown() {
    TestTaskHandle.resetLegacyProbeForTesting();
  }

  @Test
  void canCreateRetryTaskDoesNotProbeWhenTaskContextPresent() {
    TestTaskHandle handle = new TestTaskHandle(DUMMY_TASK, new Object());

    assertTrue(handle.canCreateRetryTask());
    assertFalse(TestTaskHandle.isLegacyProbeExecuted());
  }

  @Test
  void canCreateRetryTaskReturnsFalseAndNullWhenLegacyFallbackDenied() {
    TestTaskHandle.setLegacyTaskRetrySupportedForTesting(false);
    TestTaskHandle handle = new TestTaskHandle(DUMMY_TASK, null);
    TestDescriptor descriptor =
        new AbstractTestDescriptor(UniqueId.forEngine("custom").append("method", "t"), "t") {
          @Override
          public Type getType() {
            return Type.TEST;
          }
        };

    assertFalse(handle.canCreateRetryTask());
    assertNull(handle.createRetryTask(descriptor, null));
  }

  @Test
  void canCreateRetryTaskProbesLazilyOnceWhenTaskContextAbsent() {
    TestTaskHandle handle = new TestTaskHandle(DUMMY_TASK, null);

    assertFalse(TestTaskHandle.isLegacyProbeExecuted());
    assertTrue(handle.canCreateRetryTask());
    assertTrue(TestTaskHandle.isLegacyProbeExecuted());
  }
}
