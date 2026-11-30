package datadog.trace.instrumentation.maven.surefire.junit4;

import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.api.civisibility.CIConstants;
import datadog.trace.api.civisibility.InstrumentationBridge;
import datadog.trace.api.civisibility.config.LibraryCapability;
import datadog.trace.api.civisibility.config.TestIdentifier;
import datadog.trace.api.civisibility.events.TestEventsHandler;
import datadog.trace.api.civisibility.telemetry.tag.TestFrameworkInstrumentation;
import datadog.trace.api.config.CiVisibilityConfig;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.instrumentation.junit4.TestEventsHandlerHolder;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.maven.surefire.api.testset.RunOrderParameters;
import org.apache.maven.surefire.api.util.DefaultRunOrderCalculator;
import org.apache.maven.surefire.api.util.TestsToRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

@WithConfig(key = CiVisibilityConfig.CIVISIBILITY_ENABLED, value = "true")
@WithConfig(
    key = CiVisibilityConfig.CIVISIBILITY_TEST_ORDER,
    value = CIConstants.FAIL_FAST_TEST_ORDER)
class JUnit4ClassOrderInstrumentationForkedTest extends AbstractInstrumentationTest {

  private Map<String, Integer> priorities;
  private AtomicInteger factoryCalls;
  private AtomicReference<Collection<LibraryCapability>> reportedCapabilities;

  @BeforeEach
  void setUpHandlerFactory() {
    priorities = new HashMap<>();
    factoryCalls = new AtomicInteger();
    reportedCapabilities = new AtomicReference<>();

    TestEventsHandler<?, ?> handler =
        (TestEventsHandler<?, ?>)
            Proxy.newProxyInstance(
                TestEventsHandler.class.getClassLoader(),
                new Class<?>[] {TestEventsHandler.class},
                (proxy, method, args) -> {
                  if ("executionPriority".equals(method.getName())) {
                    TestIdentifier id = (TestIdentifier) args[0];
                    return priorities.getOrDefault(id.getSuite(), 0);
                  }
                  return null;
                });

    InstrumentationBridge.registerTestEventsHandlerFactory(
        new TestEventsHandler.Factory() {
          @Override
          @SuppressWarnings("unchecked")
          public <SuiteKey, TestKey> TestEventsHandler<SuiteKey, TestKey> create(
              String component,
              ContextStore<SuiteKey, datadog.trace.api.civisibility.DDTestSuite> suiteStore,
              ContextStore<TestKey, datadog.trace.api.civisibility.DDTest> testStore,
              Collection<LibraryCapability> capabilities) {
            factoryCalls.incrementAndGet();
            reportedCapabilities.set(capabilities);
            return (TestEventsHandler<SuiteKey, TestKey>) handler;
          }
        });
  }

  @AfterEach
  void tearDownHandler() {
    TestEventsHandlerHolder.stop(TestFrameworkInstrumentation.JUNIT4);
    InstrumentationBridge.registerTestEventsHandlerFactory(null);
    JUnit4ParameterizedTest.parameterFactoryCalls.set(0);
  }

  @Test
  void ordersJUnit4ClassesByExecutionPriority() {
    priorities.put(JUnit4TestA.class.getName(), 1);
    priorities.put(JUnit4TestB.class.getName(), 10);
    priorities.put(JUnit4TestC.class.getName(), 5);

    List<Class<?>> ordered = order(asList(JUnit4TestA.class, JUnit4TestB.class, JUnit4TestC.class));

    assertEquals(asList(JUnit4TestB.class, JUnit4TestC.class, JUnit4TestA.class), ordered);
    assertEquals(1, factoryCalls.get());
    assertTrue(reportedCapabilities.get().contains(LibraryCapability.FAIL_FAST));
  }

  @Test
  void leavesNonJUnit4ClassesUntouchedWithoutStartingHandler() {
    List<Class<?>> ordered = order(asList(JUnit5OnlyTestB.class, JUnit5OnlyTestA.class));

    assertEquals(asList(JUnit5OnlyTestA.class, JUnit5OnlyTestB.class), ordered);
    assertEquals(0, factoryCalls.get());
    assertNull(TestEventsHandlerHolder.HANDLERS.get(TestFrameworkInstrumentation.JUNIT4));
  }

  @Test
  void ordersJUnit4ClassesInMixedSuite() {
    priorities.put(JUnit4TestA.class.getName(), -1);
    priorities.put(JUnit4TestB.class.getName(), 10);

    List<Class<?>> ordered =
        order(asList(JUnit4TestA.class, JUnit5OnlyTestA.class, JUnit4TestB.class));

    assertEquals(asList(JUnit4TestB.class, JUnit5OnlyTestA.class, JUnit4TestA.class), ordered);
    assertEquals(1, factoryCalls.get());
  }

  @Test
  void ordersParameterizedJUnit4ClassWithoutInvokingParametersFactory() {
    priorities.put(JUnit4TestA.class.getName(), 1);
    priorities.put(JUnit4ParameterizedTest.class.getName(), 10);

    List<Class<?>> ordered = order(asList(JUnit4TestA.class, JUnit4ParameterizedTest.class));

    assertEquals(asList(JUnit4ParameterizedTest.class, JUnit4TestA.class), ordered);
    assertEquals(0, JUnit4ParameterizedTest.parameterFactoryCalls.get());
  }

  @Test
  void handlesEmptyTestsToRun() {
    List<Class<?>> ordered = order(Collections.emptyList());

    assertTrue(ordered.isEmpty());
    assertEquals(0, factoryCalls.get());
  }

  private static List<Class<?>> order(List<Class<?>> input) {
    DefaultRunOrderCalculator calculator =
        new DefaultRunOrderCalculator(new RunOrderParameters("alphabetical", null), 1);
    TestsToRun result = calculator.orderTestClasses(new TestsToRun(new LinkedHashSet<>(input)));
    List<Class<?>> ordered = new ArrayList<>();
    for (Class<?> clazz : result) {
      ordered.add(clazz);
    }
    return ordered;
  }

  public static class JUnit4TestA {
    @org.junit.Test
    public void testA() {}
  }

  public static class JUnit4TestB {
    @org.junit.Test
    public void testB() {}
  }

  public static class JUnit4TestC {
    @org.junit.Test
    public void testC() {}
  }

  @RunWith(Parameterized.class)
  public static class JUnit4ParameterizedTest {
    static final AtomicInteger parameterFactoryCalls = new AtomicInteger();

    @Parameterized.Parameters
    public static Collection<Object[]> parameters() {
      parameterFactoryCalls.incrementAndGet();
      return Collections.singletonList(new Object[] {"value"});
    }

    public JUnit4ParameterizedTest(String value) {}

    @org.junit.Test
    public void testParameterized() {}
  }

  private static class JUnit5OnlyTestA {
    @Test
    void testA() {}
  }

  private static class JUnit5OnlyTestB {
    @Test
    void testB() {}
  }
}
