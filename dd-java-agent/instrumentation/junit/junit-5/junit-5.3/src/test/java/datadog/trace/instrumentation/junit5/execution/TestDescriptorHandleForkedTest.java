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
import java.util.Collection;
import java.util.Collections;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.platform.engine.TestDescriptor;
import org.junit.platform.engine.TestSource;
import org.junit.platform.engine.TestTag;
import org.junit.platform.engine.UniqueId;
import org.junit.platform.engine.support.descriptor.AbstractTestDescriptor;

@DisableTestTrace(reason = "avoid self-tracing")
class TestDescriptorHandleForkedTest {

  private static final String FACTORY_ENGINE = "test-factory-engine";

  @BeforeEach
  void setUp() {
    TestDescriptorHandle.resetLegacyProbeForTesting();
    TestEventsHandlerHolder.stop();
    LogCollector.get().drain();
  }

  @AfterEach
  void tearDown() {
    RetryDescriptorFactories.unregister(FACTORY_ENGINE);
    TestDescriptorHandle.resetLegacyProbeForTesting();
    TestEventsHandlerHolder.stop();
    LogCollector.get().drain();
  }

  @Test
  void canCopyDoesNotProbeForRegisteredFactory() {
    RetryDescriptorFactories.register(
        FACTORY_ENGINE,
        (orig, idTransform) -> new DummyAbstractDescriptor(idTransform.apply(orig.getUniqueId())));
    TestDescriptor descriptor =
        new DummyAbstractDescriptor(UniqueId.forEngine(FACTORY_ENGINE).append("method", "t"));

    assertTrue(TestDescriptorHandle.canCopy(descriptor));
    assertFalse(TestDescriptorHandle.isLegacyProbeExecuted());
  }

  @Test
  void canCopyDoesNotProbeForNonAbstractDescriptor() {
    TestDescriptor descriptor =
        new NonAbstractDescriptor(UniqueId.forEngine("custom-non-abstract").append("method", "t"));

    assertFalse(TestDescriptorHandle.canCopy(descriptor));
    assertFalse(TestDescriptorHandle.isLegacyProbeExecuted());
  }

  @Test
  void canCopyProbesLazilyOnceAndClonesLegacyAbstractDescriptor() {
    UniqueId parentId = UniqueId.forEngine("legacy-engine").append("class", "Suite");
    DummyAbstractDescriptor parent = new DummyAbstractDescriptor(parentId);
    DummyAbstractDescriptor leaf = new DummyAbstractDescriptor(parentId.append("method", "t"));
    leaf.setParent(parent);

    assertFalse(TestDescriptorHandle.isLegacyProbeExecuted());
    assertTrue(TestDescriptorHandle.canCopy(leaf));
    assertTrue(TestDescriptorHandle.isLegacyProbeExecuted());

    TestDescriptorHandle handle = new TestDescriptorHandle(leaf);
    TestDescriptor copy =
        handle.withIdSuffix(singletonMap(JUnitPlatformUtils.RETRY_DESCRIPTOR_ID_SUFFIX, "1"));

    assertNotNull(copy);
    assertNotSame(leaf, copy);
    assertEquals(
        leaf.getUniqueId().append(JUnitPlatformUtils.RETRY_DESCRIPTOR_ID_SUFFIX, "1"),
        copy.getUniqueId());
    assertSame(parent, copy.getParent().orElse(null));
  }

  @Test
  void canCopyAndCopyReturnFalseAndNullWhenLegacyFallbackDenied() {
    TestDescriptorHandle.setLegacyCopySupportedForTesting(false);
    DummyAbstractDescriptor leaf =
        new DummyAbstractDescriptor(UniqueId.forEngine("legacy-engine").append("method", "t"));

    assertFalse(TestDescriptorHandle.canCopy(leaf));
    TestDescriptorHandle handle = new TestDescriptorHandle(leaf);
    assertNull(
        handle.withIdSuffix(singletonMap(JUnitPlatformUtils.RETRY_DESCRIPTOR_ID_SUFFIX, "1")));
  }

  @Test
  void retrySupportTelemetryReportsOncePerEngineWithDetailsAndSanitizedTags() {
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
    assertTrue(entry.message.contains(JavaVirtualMachine.getRuntimeVersion()), entry.message);
    assertTrue(entry.message.contains(JavaVirtualMachine.getRuntimeVendor()), entry.message);
    assertTrue(entry.message.contains("descriptor_copy_unsupported"), entry.message);

    assertNotNull(entry.tags);
    assertTrue(entry.tags.contains("ci_visibility:true"), entry.tags);
    assertTrue(entry.tags.contains("test_framework:junit5"), entry.tags);
    assertTrue(entry.tags.contains("test_framework_version:5.12.2"), entry.tags);
    assertTrue(entry.tags.contains("test_engine:junit-jupiter"), entry.tags);
    assertTrue(
        entry.tags.contains("retry_unsupported_reason:descriptor_copy_unsupported"), entry.tags);

    // Different engine reports independently, with tag sanitization.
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

  private static final class DummyAbstractDescriptor extends AbstractTestDescriptor {
    DummyAbstractDescriptor(UniqueId uniqueId) {
      super(uniqueId, "dummy");
    }

    @Override
    public Type getType() {
      return Type.TEST;
    }
  }

  private static final class NonAbstractDescriptor implements TestDescriptor {
    private final UniqueId uniqueId;

    NonAbstractDescriptor(UniqueId uniqueId) {
      this.uniqueId = uniqueId;
    }

    @Override
    public UniqueId getUniqueId() {
      return uniqueId;
    }

    @Override
    public String getDisplayName() {
      return "non-abstract";
    }

    @Override
    public Set<TestTag> getTags() {
      return Collections.emptySet();
    }

    @Override
    public Optional<TestSource> getSource() {
      return Optional.empty();
    }

    @Override
    public Optional<TestDescriptor> getParent() {
      return Optional.empty();
    }

    @Override
    public void setParent(TestDescriptor parent) {}

    @Override
    public Set<? extends TestDescriptor> getChildren() {
      return Collections.emptySet();
    }

    @Override
    public void addChild(TestDescriptor descriptor) {}

    @Override
    public void removeChild(TestDescriptor descriptor) {}

    @Override
    public void removeFromHierarchy() {}

    @Override
    public Type getType() {
      return Type.TEST;
    }

    @Override
    public Optional<? extends TestDescriptor> findByUniqueId(UniqueId uniqueId) {
      return Optional.empty();
    }
  }
}
