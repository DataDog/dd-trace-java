package org.example;

import datadog.trace.instrumentation.junit5.execution.RetryDescriptorFactories;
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

/** A hierarchical engine that can supply either no retry descriptor or exactly one. */
public class TestRetryEngine extends HierarchicalTestEngine<EngineExecutionContext>
    implements AutoCloseable {
  private final String engineId;
  private final int failFrom;
  public int executions;

  public TestRetryEngine() {
    this("custom", 1);
  }

  private TestRetryEngine(String engineId, int failFrom) {
    this.engineId = engineId;
    this.failFrom = failFrom;
  }

  /** A zero failure threshold lets every execution pass. */
  public static TestRetryEngine withOneRetry(int failFrom) {
    String engineId = "custom-single-retry-" + UUID.randomUUID();
    RetryDescriptorFactories.register(engineId, (original, id) -> ((Leaf) original).copyOnce(id));
    return new TestRetryEngine(engineId, failFrom);
  }

  @Override
  public void close() {
    RetryDescriptorFactories.unregister(engineId);
  }

  @Override
  public String getId() {
    return engineId;
  }

  @Override
  public TestDescriptor discover(EngineDiscoveryRequest request, UniqueId id) {
    TestDescriptor root = new EngineDescriptor(id, "custom");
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
    if (failFrom > 0 && executions >= failFrom) {
      throw new AssertionError("test body failed");
    }
  }

  private final class Leaf extends AbstractTestDescriptor implements Node<EngineExecutionContext> {
    Leaf(UniqueId id) {
      super(id, "test", MethodSource.from(TestRetryEngine.class.getName(), "test"));
    }

    Leaf copyOnce(UniqueId id) {
      return executions == 0 ? new Leaf(id) : null;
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
