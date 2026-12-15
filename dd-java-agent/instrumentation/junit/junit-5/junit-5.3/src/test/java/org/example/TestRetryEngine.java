package org.example;

import datadog.trace.instrumentation.junit5.execution.RetryDescriptorFactories;
import java.util.Optional;
import java.util.UUID;
import org.junit.platform.engine.EngineDiscoveryRequest;
import org.junit.platform.engine.ExecutionRequest;
import org.junit.platform.engine.TestDescriptor;
import org.junit.platform.engine.UniqueId;
import org.junit.platform.engine.support.descriptor.AbstractTestDescriptor;
import org.junit.platform.engine.support.descriptor.ClassSource;
import org.junit.platform.engine.support.descriptor.EngineDescriptor;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.engine.support.hierarchical.EngineExecutionContext;
import org.junit.platform.engine.support.hierarchical.HierarchicalTestEngine;
import org.junit.platform.engine.support.hierarchical.Node;

/**
 * Minimal third-party {@link HierarchicalTestEngine} used to test graceful retry degradation and
 * telemetry for engines without a working {@code RetryDescriptorFactory}.
 */
public class TestRetryEngine extends HierarchicalTestEngine<EngineExecutionContext>
    implements AutoCloseable {
  private final String engineId;
  private final String version;
  private final int failCount;
  private final boolean registeredFactory;
  public int executions;

  public TestRetryEngine(String engineId, String version, int failCount) {
    this(engineId, version, failCount, false);
  }

  private TestRetryEngine(
      String engineId, String version, int failCount, boolean registeredFactory) {
    this.engineId = engineId;
    this.version = version;
    this.failCount = failCount;
    this.registeredFactory = registeredFactory;
  }

  /** Registers a factory whose {@code canCopy} defaults to true but {@code copy} returns null. */
  public static TestRetryEngine withFailingFactory(String version, int failCount) {
    String engineId = "custom-failing-factory-" + UUID.randomUUID();
    RetryDescriptorFactories.register(engineId, (original, newId) -> null);
    return new TestRetryEngine(engineId, version, failCount, true);
  }

  @Override
  public void close() {
    if (registeredFactory) {
      RetryDescriptorFactories.unregister(engineId);
    }
  }

  @Override
  public String getId() {
    return engineId;
  }

  @Override
  public Optional<String> getVersion() {
    return Optional.ofNullable(version);
  }

  @Override
  public TestDescriptor discover(EngineDiscoveryRequest request, UniqueId id) {
    TestDescriptor root = new EngineDescriptor(id, engineId);
    TestDescriptor suite =
        new AbstractTestDescriptor(
            id.append("class", getClass().getName()), "suite", ClassSource.from(getClass())) {
          @Override
          public Type getType() {
            return Type.CONTAINER;
          }
        };
    root.addChild(suite);
    suite.addChild(new Leaf(suite.getUniqueId().append("method", "test")));
    return root;
  }

  @Override
  protected EngineExecutionContext createExecutionContext(ExecutionRequest request) {
    return new EngineExecutionContext() {};
  }

  public void test() {
    executions++;
    if (executions <= failCount) {
      throw new AssertionError("test body failed");
    }
  }

  private final class Leaf extends AbstractTestDescriptor implements Node<EngineExecutionContext> {
    Leaf(UniqueId id) {
      super(id, "test", MethodSource.from(TestRetryEngine.class.getName(), "test"));
    }

    @Override
    public Type getType() {
      return Type.TEST;
    }

    @Override
    public SkipResult shouldBeSkipped(EngineExecutionContext context) {
      return SkipResult.doNotSkip();
    }

    @Override
    public EngineExecutionContext execute(
        EngineExecutionContext context, DynamicTestExecutor executor) {
      test();
      return context;
    }
  }
}
