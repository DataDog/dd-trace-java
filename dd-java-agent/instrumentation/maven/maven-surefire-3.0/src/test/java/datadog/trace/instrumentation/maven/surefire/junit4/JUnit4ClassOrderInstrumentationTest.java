package datadog.trace.instrumentation.maven.surefire.junit4;

import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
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
import org.junit.runners.BlockJUnit4ClassRunner;
import org.junit.runners.Parameterized;
import org.junit.runners.model.InitializationError;

@WithConfig(key = CiVisibilityConfig.CIVISIBILITY_ENABLED, value = "true")
@WithConfig(
    key = CiVisibilityConfig.CIVISIBILITY_TEST_ORDER,
    value = CIConstants.FAIL_FAST_TEST_ORDER)
class JUnit4ClassOrderInstrumentationTest extends AbstractInstrumentationTest {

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
  void preservesOrderWhenJupiterClassHasMissingRunWithRunner() throws Exception {
    Class<?> jupiterWithMissingRunner =
        loadWithoutRunner(JUnit5WithMissingRunner.class, MissingCustomRunner.class);
    assertThrows(
        TypeNotPresentException.class,
        () -> jupiterWithMissingRunner.getAnnotation(RunWith.class).value());

    List<Class<?>> ordered = order(asList(JUnit5OnlyTestB.class, jupiterWithMissingRunner));

    assertEquals(asList(JUnit5OnlyTestB.class, jupiterWithMissingRunner), ordered);
    assertEquals(0, factoryCalls.get());
    assertNull(TestEventsHandlerHolder.HANDLERS.get(TestFrameworkInstrumentation.JUNIT4));
  }

  @Test
  void preservesJUnit4OrderingWhenAnotherClassHasMissingRunWithRunner() throws Exception {
    Class<?> junit4WithMissingRunner =
        loadWithoutRunner(JUnit4WithMissingRunner.class, MissingCustomRunner.class);
    assertThrows(
        TypeNotPresentException.class,
        () -> junit4WithMissingRunner.getAnnotation(RunWith.class).value());

    priorities.put(JUnit4TestA.class.getName(), -1);
    priorities.put(JUnit4TestB.class.getName(), 10);

    List<Class<?>> ordered =
        order(asList(JUnit4TestA.class, junit4WithMissingRunner, JUnit4TestB.class));

    assertEquals(asList(JUnit4TestB.class, junit4WithMissingRunner, JUnit4TestA.class), ordered);
    assertEquals(1, factoryCalls.get());
  }

  @Test
  void handlesEmptyTestsToRun() {
    List<Class<?>> ordered = order(Collections.emptyList());

    assertTrue(ordered.isEmpty());
    assertEquals(0, factoryCalls.get());
  }

  private static Class<?> loadWithoutRunner(Class<?> testClass, Class<?> hiddenRunner)
      throws Exception {
    String testClassName = testClass.getName();
    String hiddenRunnerName = hiddenRunner.getName();
    byte[] bytecode = readClassBytes(testClass);
    ClassLoader loader =
        new ClassLoader(testClass.getClassLoader()) {
          @Override
          protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (hiddenRunnerName.equals(name)) {
              throw new ClassNotFoundException(name);
            }
            if (testClassName.equals(name)) {
              Class<?> loaded = findLoadedClass(name);
              if (loaded == null) {
                loaded = defineClass(name, bytecode, 0, bytecode.length);
              }
              if (resolve) {
                resolveClass(loaded);
              }
              return loaded;
            }
            return super.loadClass(name, resolve);
          }
        };
    return Class.forName(testClassName, false, loader);
  }

  private static byte[] readClassBytes(Class<?> clazz) throws IOException {
    String resource = clazz.getName().replace('.', '/') + ".class";
    try (InputStream in = clazz.getClassLoader().getResourceAsStream(resource)) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buffer = new byte[4096];
      int read;
      while ((read = in.read(buffer)) != -1) {
        out.write(buffer, 0, read);
      }
      return out.toByteArray();
    }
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

  public static class MissingCustomRunner extends BlockJUnit4ClassRunner {
    public MissingCustomRunner(Class<?> klass) throws InitializationError {
      super(klass);
    }
  }

  @RunWith(MissingCustomRunner.class)
  private static class JUnit5WithMissingRunner {
    @Test
    void testJupiter() {}
  }

  @RunWith(MissingCustomRunner.class)
  public static class JUnit4WithMissingRunner {
    @org.junit.Test
    public void testJUnit4() {}
  }
}
