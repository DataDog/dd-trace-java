package org.example;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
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
 * Minimal third-party {@link HierarchicalTestEngine} without a registered {@code
 * RetryDescriptorFactory}, exercising both the legacy {@code AbstractTestDescriptor} Unsafe
 * fallback and non-cloneable descriptors that degrade cleanly without retries.
 */
public class TestRetryEngine extends HierarchicalTestEngine<EngineExecutionContext> {
  private final String engineId;
  private final String version;
  private final int failCount;
  private final boolean abstractDescriptor;
  public int executions;

  public TestRetryEngine(String engineId, String version, int failCount) {
    this(engineId, version, failCount, true);
  }

  public static TestRetryEngine unsupported(String engineId, String version, int failCount) {
    return new TestRetryEngine(engineId, version, failCount, false);
  }

  private TestRetryEngine(
      String engineId, String version, int failCount, boolean abstractDescriptor) {
    this.engineId = engineId;
    this.version = version;
    this.failCount = failCount;
    this.abstractDescriptor = abstractDescriptor;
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
    Leaf leaf = new Leaf(suite.getUniqueId().append("method", "test"));
    suite.addChild(abstractDescriptor ? leaf : nonAbstractProxy(leaf));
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

  private static TestDescriptor nonAbstractProxy(Leaf delegate) {
    return (TestDescriptor)
        Proxy.newProxyInstance(
            TestRetryEngine.class.getClassLoader(),
            new Class<?>[] {TestDescriptor.class, Node.class},
            (proxy, method, args) -> {
              if ("equals".equals(method.getName())) {
                return proxy == args[0];
              }
              if ("hashCode".equals(method.getName())) {
                return System.identityHashCode(proxy);
              }
              try {
                return method.invoke(delegate, args);
              } catch (InvocationTargetException e) {
                throw e.getTargetException();
              }
            });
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
