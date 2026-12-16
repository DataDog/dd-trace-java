package datadog.trace.instrumentation.junit5.execution;

import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.api.DisableTestTrace;
import datadog.trace.api.telemetry.LogCollector;
import datadog.trace.instrumentation.junit5.JUnitPlatformUtils;
import datadog.trace.instrumentation.junit5.TestEventsHandlerHolder;
import java.util.Collection;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.platform.engine.TestDescriptor;
import org.junit.platform.engine.UniqueId;
import org.junit.platform.engine.support.descriptor.AbstractTestDescriptor;

@DisableTestTrace(reason = "avoid self-tracing")
class TestDescriptorHandleForkedTest {

  @BeforeEach
  @AfterEach
  void resetTelemetryState() {
    TestEventsHandlerHolder.stop();
    LogCollector.get().drain();
  }

  @Test
  void registeredFactoryCopiesWithParentPreservedAndUnknownEngineDegradesCleanly() {
    String factoryEngine = "test-factory-engine-" + UUID.randomUUID();
    RetryDescriptorFactories.register(
        factoryEngine,
        new RetryDescriptorFactory() {
          @Override
          public boolean canCopy(TestDescriptor original) {
            return original instanceof DummyAbstractDescriptor;
          }

          @Override
          public TestDescriptor copy(TestDescriptor original, UniqueId newId) {
            return new DummyAbstractDescriptor(newId);
          }
        });
    try {
      UniqueId parentId = UniqueId.forEngine(factoryEngine).append("class", "Suite");
      DummyAbstractDescriptor parent = new DummyAbstractDescriptor(parentId);
      DummyAbstractDescriptor leaf = new DummyAbstractDescriptor(parentId.append("method", "t"));
      leaf.setParent(parent);

      assertTrue(TestDescriptorHandle.canCopy(leaf));
      TestDescriptorHandle handle = new TestDescriptorHandle(leaf);
      assertTrue(handle.isValid());
      TestDescriptor copy =
          handle.withIdSuffix(singletonMap(JUnitPlatformUtils.RETRY_DESCRIPTOR_ID_SUFFIX, "1"));

      assertNotNull(copy);
      assertNotSame(leaf, copy);
      assertEquals(
          leaf.getUniqueId().append(JUnitPlatformUtils.RETRY_DESCRIPTOR_ID_SUFFIX, "1"),
          copy.getUniqueId());
      assertSame(parent, copy.getParent().orElse(null));
    } finally {
      RetryDescriptorFactories.unregister(factoryEngine);
    }

    assertFalse(TestDescriptorHandle.canCopy(null));
    DummyAbstractDescriptor unsupported =
        new DummyAbstractDescriptor(UniqueId.forEngine("custom-unsupported").append("method", "t"));
    assertFalse(TestDescriptorHandle.canCopy(unsupported));
    TestDescriptorHandle unsupportedHandle = new TestDescriptorHandle(unsupported);
    assertFalse(unsupportedHandle.isValid());
    assertNull(
        unsupportedHandle.withIdSuffix(
            singletonMap(JUnitPlatformUtils.RETRY_DESCRIPTOR_ID_SUFFIX, "1")));
  }

  @Test
  void retrySupportTelemetryReportsOncePerEngineWithSanitizedTagsAndCap() {
    TestEventsHandlerHolder.registerEngineVersion("custom-engine", "1.2.3");

    RetrySupportTelemetry.reportUnsupportedRetries("custom-engine", false, true);
    RetrySupportTelemetry.reportUnsupportedRetries("custom-engine", false, true);

    Collection<LogCollector.RawLogMessage> logs = LogCollector.get().drain();
    assertEquals(1, logs.size());

    LogCollector.RawLogMessage entry = logs.iterator().next();
    assertEquals("WARN", entry.logLevel);
    assertEquals(1, entry.count);
    assertNull(entry.throwable);
    assertTrue(entry.message.contains("custom-engine"), entry.message);
    assertTrue(entry.message.contains("version=1.2.3"), entry.message);
    assertTrue(entry.message.contains("descriptor_copy_unsupported"), entry.message);

    assertNotNull(entry.tags);
    assertTrue(entry.tags.contains("ci_visibility:true"), entry.tags);
    assertTrue(entry.tags.contains("test_framework:custom-engine"), entry.tags);
    assertTrue(entry.tags.contains("test_framework_version:1.2.3"), entry.tags);
    assertTrue(entry.tags.contains("test_engine:custom-engine"), entry.tags);
    assertTrue(
        entry.tags.contains("retry_unsupported_reason:descriptor_copy_unsupported"), entry.tags);

    TestEventsHandlerHolder.registerEngineVersion("custom,engine:2", "2.0 beta");
    RetrySupportTelemetry.reportUnsupportedRetries("custom,engine:2", false, false);
    Collection<LogCollector.RawLogMessage> secondLogs = LogCollector.get().drain();
    assertEquals(1, secondLogs.size());
    LogCollector.RawLogMessage second = secondLogs.iterator().next();
    assertTrue(second.tags.contains("test_engine:custom_engine_2"), second.tags);
    assertTrue(second.tags.contains("test_framework_version:2.0_beta"), second.tags);
    assertTrue(
        second.tags.contains("retry_unsupported_reason:descriptor_and_task_unsupported"),
        second.tags);

    RetrySupportTelemetry.reportUnsupportedRetries("custom-engine-3", true, false);
    RetrySupportTelemetry.reportUnsupportedRetries("custom-engine-4", false, true);
    // Fifth distinct engine in the same session is capped to protect LogCollector capacity.
    RetrySupportTelemetry.reportUnsupportedRetries("custom-engine-5", false, true);
    Collection<LogCollector.RawLogMessage> cappedLogs = LogCollector.get().drain();
    assertEquals(2, cappedLogs.size());
    assertTrue(
        cappedLogs.stream()
            .anyMatch(msg ->
                msg.tags != null
                    && msg.tags.contains("retry_unsupported_reason:task_creation_unsupported")));
  }

  private static final class DummyAbstractDescriptor extends AbstractTestDescriptor {
    DummyAbstractDescriptor(UniqueId uniqueId) {
      super(uniqueId, "dummy");
    }

    @Override
    public Type getType() {
      return Type.TEST;
    }
  }
}
