package org.example;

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

/** A hierarchical engine with a leaf that has no registered retry descriptor factory. */
public class TestFailedCustomEngine extends HierarchicalTestEngine<EngineExecutionContext> {
  public int executions;

  @Override
  public String getId() {
    return "custom";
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
    suite.addChild(new Leaf(suite.getUniqueId().append("method", "failure")));
    return root;
  }

  @Override
  protected EngineExecutionContext createExecutionContext(ExecutionRequest request) {
    return new EngineExecutionContext() {};
  }

  public void failure() {
    executions++;
    throw new AssertionError("test body failed");
  }

  private final class Leaf extends AbstractTestDescriptor implements Node<EngineExecutionContext> {
    Leaf(UniqueId id) {
      super(id, "failure", MethodSource.from(TestFailedCustomEngine.class.getName(), "failure"));
    }

    @Override
    public Type getType() {
      return Type.TEST;
    }

    @Override
    public EngineExecutionContext execute(
        EngineExecutionContext context, DynamicTestExecutor executor) {
      failure();
      return context;
    }
  }
}
