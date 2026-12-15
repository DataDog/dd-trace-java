package datadog.trace.instrumentation.junit5.execution;

import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.environment.JavaVirtualMachine;
import datadog.trace.api.DisableTestTrace;
import datadog.trace.api.telemetry.LogCollector;
import datadog.trace.instrumentation.junit5.JUnitPlatformUtils;
import datadog.trace.instrumentation.junit5.TestEventsHandlerHolder;
import java.lang.reflect.Proxy;
import java.time.LocalDate;
import java.util.Collection;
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
  void lazyProbeSkipsRegisteredFactoryAndNonAbstractThenClonesPerDescriptorClass() {
    // 1. Registered factory does not trigger the legacy probe
    String factoryEngine = "test-factory-engine";
    RetryDescriptorFactories.register(
        factoryEngine,
        (orig, idTransform) -> new DummyAbstractDescriptor(idTransform.apply(orig.getUniqueId())));
    assertTrue(
        TestDescriptorHandle.canCopy(
            new DummyAbstractDescriptor(UniqueId.forEngine(factoryEngine).append("method", "t"))));
    assertFalse(TestDescriptorHandle.isLegacyProbeExecuted());

    // 2. Non-AbstractTestDescriptor returns false/null without triggering the legacy probe
    TestDescriptor nonAbstract =
        nonAbstractDescriptor(UniqueId.forEngine("custom-non-abstract").append("method", "t"));
    assertFalse(TestDescriptorHandle.canCopy(nonAbstract));
    assertFalse(TestDescriptorHandle.isLegacyProbeExecuted());
    assertNull(
        new TestDescriptorHandle(nonAbstract)
            .withIdSuffix(singletonMap(JUnitPlatformUtils.RETRY_DESCRIPTOR_ID_SUFFIX, "1")));

    // 3. Uncloneable class failure is scoped per class and does not poison cloneable descriptors
    assertFalse(
        TestDescriptorHandle.isLegacyDescriptorClassSupported(AbstractTestDescriptor.class));
    if (JavaVirtualMachine.isJavaVersionAtLeast(17)) {
      assertFalse(TestDescriptorHandle.isLegacyDescriptorClassSupported(LocalDate.class));
    }
    assertTrue(TestDescriptorHandle.isLegacyProbeExecuted());

    // 4. Cloneable AbstractTestDescriptor still clones cleanly with parent preserved
    UniqueId parentId = UniqueId.forEngine("legacy-engine").append("class", "Suite");
    DummyAbstractDescriptor parent = new DummyAbstractDescriptor(parentId);
    DummyAbstractDescriptor leaf = new DummyAbstractDescriptor(parentId.append("method", "t"));
    leaf.setParent(parent);

    assertTrue(TestDescriptorHandle.canCopy(leaf));
    TestDescriptor copy =
        new TestDescriptorHandle(leaf)
            .withIdSuffix(singletonMap(JUnitPlatformUtils.RETRY_DESCRIPTOR_ID_SUFFIX, "1"));

    assertNotNull(copy);
    assertNotSame(leaf, copy);
    assertEquals(
        leaf.getUniqueId().append(JUnitPlatformUtils.RETRY_DESCRIPTOR_ID_SUFFIX, "1"),
        copy.getUniqueId());
    assertSame(parent, copy.getParent().orElse(null));
  }

  @Test
  void retrySupportTelemetryReportsOncePerEngineWithSanitizedTags() {
    TestEventsHandlerHolder.registerEngineVersion("junit-jupiter", "5.12.2");

    RetrySupportTelemetry.reportUnsupportedRetries("junit-jupiter", false, true);
    RetrySupportTelemetry.reportUnsupportedRetries("junit-jupiter", false, true);

    Collection<LogCollector.RawLogMessage> logs = LogCollector.get().drain();
    assertEquals(1, logs.size());

    LogCollector.RawLogMessage entry = logs.iterator().next();
    assertEquals("WARN", entry.logLevel);
    assertEquals(1, entry.count);
    assertNull(entry.throwable);
    assertTrue(entry.message.contains("junit5"), entry.message);
    assertTrue(entry.message.contains("version=5.12.2"), entry.message);
    assertTrue(entry.message.contains("engine=junit-jupiter"), entry.message);
    assertTrue(entry.message.contains("descriptor_copy_unsupported"), entry.message);

    assertNotNull(entry.tags);
    assertTrue(entry.tags.contains("ci_visibility:true"), entry.tags);
    assertTrue(entry.tags.contains("test_framework:junit5"), entry.tags);
    assertTrue(entry.tags.contains("test_framework_version:5.12.2"), entry.tags);
    assertTrue(entry.tags.contains("test_engine:junit-jupiter"), entry.tags);
    assertTrue(
        entry.tags.contains("retry_unsupported_reason:descriptor_copy_unsupported"), entry.tags);

    TestEventsHandlerHolder.registerEngineVersion("custom,engine:1", "2.0 beta");
    RetrySupportTelemetry.reportUnsupportedRetries("custom,engine:1", false, false);
    Collection<LogCollector.RawLogMessage> secondLogs = LogCollector.get().drain();
    assertEquals(1, secondLogs.size());
    LogCollector.RawLogMessage second = secondLogs.iterator().next();
    assertTrue(second.tags.contains("test_engine:custom_engine_1"), second.tags);
    assertTrue(second.tags.contains("test_framework_version:2.0_beta"), second.tags);
    assertTrue(
        second.tags.contains("retry_unsupported_reason:descriptor_and_task_unsupported"),
        second.tags);
  }

  private static TestDescriptor nonAbstractDescriptor(UniqueId id) {
    return (TestDescriptor)
        Proxy.newProxyInstance(
            TestDescriptor.class.getClassLoader(),
            new Class<?>[] {TestDescriptor.class},
            (proxy, method, args) -> "getUniqueId".equals(method.getName()) ? id : null);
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
