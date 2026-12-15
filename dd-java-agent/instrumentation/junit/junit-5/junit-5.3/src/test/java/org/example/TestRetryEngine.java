package org.example;

import java.util.Optional;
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
 * A minimal third-party {@link HierarchicalTestEngine} without a registered {@code
 * RetryDescriptorFactory}, used to exercise the legacy Unsafe/reflection fallback and graceful
 * degradation when retries are unsupported.
 */
public class TestRetryEngine extends HierarchicalTestEngine<EngineExecutionContext> {
  private final String engineId;
  private final String version;
  private final int failCount;
  public int executions;

  public TestRetryEngine() {
    this("custom-engine", "1.2.3", Integer.MAX_VALUE);
  }

  public TestRetryEngine(String engineId, String version, int failCount) {
    this.engineId = engineId;
    this.version = version;
    this.failCount = failCount;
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
    public EngineExecutionContext execute(
        EngineExecutionContext context, DynamicTestExecutor executor) {
      test();
      return context;
    }
  }
}
