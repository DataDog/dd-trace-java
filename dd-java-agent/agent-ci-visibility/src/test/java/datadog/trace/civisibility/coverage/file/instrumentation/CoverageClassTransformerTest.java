package datadog.trace.civisibility.coverage.file.instrumentation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import datadog.communication.util.IOUtils;
import datadog.trace.api.civisibility.coverage.CoveragePerTestBridge;
import datadog.trace.api.civisibility.coverage.CoverageProbes;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CoverageClassTransformerTest {
  private static final String PACKAGE_PREFIX =
      "datadog/trace/civisibility/coverage/file/instrumentation/";

  @AfterEach
  void tearDown() {
    CoveragePerTestBridge.removeThreadLocalCoverageProbes();
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "<init>",
      "<clinit>",
      "$init$",
      "play$api$Logging$_setter_$logger_$eq",
      "datadog$trace$civisibility$coverage$file$instrumentation$ScalaLoggingTrait$_"
      + "setter_$logName_$eq",
      "$lessinit$greater$default$1",
      "$lessinit$greater$default$12"
  })
  void isConstructorOrInitializerMatchesConstructorsAndInitializers(String methodName) {
    assertTrue(CoverageUtils.isConstructorOrInitializer(methodName));
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "doWork",
      "init",
      "clinit",
      "mutableTag_$eq",
      "apply",
      "lambda$test$0",
      "$anonfun$new$1",
      "setter"
  })
  void isConstructorOrInitializerDoesNotMatchRegularMethods(String methodName) {
    assertFalse(CoverageUtils.isConstructorOrInitializer(methodName));
  }

  @Test
  void isConstructorOrInitializerHandlesNull() {
    assertFalse(CoverageUtils.isConstructorOrInitializer(null));
  }

  @Test
  void defaultModeRecordsCoverageOnJavaConstructorAndStaticInitializer() throws Exception {
    RecordingProbes probes = new RecordingProbes();
    CoveragePerTestBridge.setThreadLocalCoverageProbes(probes);

    TransformingClassLoader loader = newLoader(false);
    Class<?> serviceClass = loader.loadClass(JavaSampleService.class.getName());
    serviceClass.getDeclaredConstructor().newInstance();

    assertTrue(probes.recordedClassNames.contains(JavaSampleService.class.getName()));
  }

  @Test
  void excludeConstructorsSkipsJavaConstructorAndStaticInitializerButRecordsMethodAndFieldAccess()
      throws Exception {
    RecordingProbes probes = new RecordingProbes();
    CoveragePerTestBridge.setThreadLocalCoverageProbes(probes);

    TransformingClassLoader loader = newLoader(true);
    Class<?> serviceClass = loader.loadClass(JavaSampleService.class.getName());
    Class<?> callerClass = loader.loadClass(JavaSampleCaller.class.getName());
    // Instantiation runs both <clinit> and <init>, neither should record coverage.
    Object service = serviceClass.getDeclaredConstructor().newInstance();
    assertFalse(
        probes.recordedClassNames.contains(JavaSampleService.class.getName()),
        "Constructor and static initializer must not record coverage when excluded"
    );
    // Calling a regular method on the service must record coverage.
    Method compute = serviceClass.getDeclaredMethod("compute");
    assertEquals(42, compute.invoke(service));
    assertTrue(
        probes.recordedClassNames.contains(JavaSampleService.class.getName()),
        "Regular method invocation must record coverage"
    );
    // Accessing a static field from another class's regular method must still record coverage.
    probes.recordedClassNames.clear();
    Method readStaticField = callerClass.getDeclaredMethod("readStaticToken");
    readStaticField.invoke(null);
    assertTrue(
        probes.recordedClassNames.contains(JavaSampleService.class.getName()),
        "External field access from a regular method must still record coverage"
    );
    // Reading another class's field from inside a constructor must still record the field owner
    // (without recording the constructor's own class).
    probes.recordedClassNames.clear();
    Class<?> fieldReaderCtorClass = loader.loadClass(JavaFieldReadingConstructor.class.getName());
    fieldReaderCtorClass.getDeclaredConstructor().newInstance();
    assertFalse(
        probes.recordedClassNames.contains(JavaFieldReadingConstructor.class.getName()),
        "Constructor's own class must not be recorded when excluded"
    );
    assertTrue(
        probes.recordedClassNames.contains(JavaSampleService.class.getName()),
        "External field read from inside a constructor must still record the field owner"
    );
  }

  @Test
  void defaultModeRecordsCoverageOnScalaConstructorAndTraitInit() throws Exception {
    RecordingProbes probes = new RecordingProbes();
    CoveragePerTestBridge.setThreadLocalCoverageProbes(probes);

    TransformingClassLoader loader = newLoader(false);
    String serviceName =
        "datadog.trace.civisibility.coverage.file.instrumentation.ScalaInjectedService";
    String traitName = "datadog.trace.civisibility.coverage.file.instrumentation.ScalaLoggingTrait";
    String depName = "datadog.trace.civisibility.coverage.file.instrumentation.ScalaDependency";

    Class<?> serviceClass = loader.loadClass(serviceName);
    Class<?> depClass = loader.loadClass(depName);
    Object dep = depClass.getDeclaredConstructor().newInstance();
    serviceClass.getDeclaredConstructor(depClass).newInstance(dep);

    assertTrue(probes.recordedClassNames.contains(serviceName));
    assertTrue(
        probes.recordedClassNames
          .stream()
          .anyMatch(name -> name.startsWith(traitName)),
        "Trait initializer should be recorded in default mode"
    );
    assertTrue(probes.recordedClassNames.contains(depName));
  }

  @Test
  void excludeConstructorsSkipsScalaConstructorTraitInitAndCompanionInitButRecordsMethods()
      throws Exception {
    RecordingProbes probes = new RecordingProbes();
    CoveragePerTestBridge.setThreadLocalCoverageProbes(probes);

    TransformingClassLoader loader = newLoader(true);
    String serviceName =
        "datadog.trace.civisibility.coverage.file.instrumentation.ScalaInjectedService";
    String companionName = serviceName + "$";
    String traitName = "datadog.trace.civisibility.coverage.file.instrumentation.ScalaLoggingTrait";
    String depName = "datadog.trace.civisibility.coverage.file.instrumentation.ScalaDependency";
    String fixtureRunnerName =
        "datadog.trace.civisibility.coverage.file.instrumentation.ScalaFixtureRunner";

    Class<?> serviceClass = loader.loadClass(serviceName);
    Class<?> depClass = loader.loadClass(depName);
    Class<?> companionClass = loader.loadClass(companionName);
    // 1. Primary constructor with trait $init$ + $_setter_$ + dependency construction: no coverage.
    Object dep = depClass.getDeclaredConstructor().newInstance();
    Object service = serviceClass.getDeclaredConstructor(depClass).newInstance(dep);
    // 2. Secondary constructor + default constructor parameter helper
    // ($lessinit$greater$default$1):
    serviceClass.getDeclaredConstructor(String.class).newInstance("secondary");
    Method defaultArgHelper = serviceClass.getDeclaredMethod("$lessinit$greater$default$1");
    Object defaultDep = defaultArgHelper.invoke(null);
    serviceClass.getDeclaredConstructor(depClass).newInstance(defaultDep);
    // 3. Companion object static initialization (<clinit> + <init>) via MODULE$ access:
    companionClass.getField("MODULE$").get(null);

    assertEquals(
        Collections.emptySet(),
        probes.recordedClassNames,
        "Constructing Scala classes, traits, and companion objects must not record coverage"
    );
    // 4. Regular method on service records service and dependency.
    assertEquals("svc-42", serviceClass.getDeclaredMethod("work").invoke(service));
    assertTrue(probes.recordedClassNames.contains(serviceName));
    assertTrue(probes.recordedClassNames.contains(depName));
    assertFalse(probes.recordedClassNames
      .stream()
      .anyMatch(name -> name.startsWith(traitName)));
    // 5. Regular method on trait records trait (Scala 2.11 uses $class, Scala 2.12+/3 uses trait).
    probes.recordedClassNames.clear();
    serviceClass.getDeclaredMethod("format", String.class).invoke(service, "hello");
    assertTrue(
        probes.recordedClassNames
          .stream()
          .anyMatch(name -> name.startsWith(traitName)),
        "Regular method on trait must record trait coverage"
    );
    // 6. Regular mutable var setter (mutableTag_$eq) is NOT excluded.
    probes.recordedClassNames.clear();
    serviceClass.getDeclaredMethod("mutableTag_$eq", String.class).invoke(service, "updated");
    assertTrue(probes.recordedClassNames.contains(serviceName));
    // 7. Regular method on companion object records companion object.
    probes.recordedClassNames.clear();
    Object companion = companionClass.getField("MODULE$").get(null);
    assertEquals("default", companionClass.getDeclaredMethod("helper").invoke(companion));
    assertTrue(probes.recordedClassNames.contains(companionName));
    // 8. ScalaTest fixture-context object pattern (in new Fixture { service.work() }):
    // Calling service.work() from inside an anonymous class constructor still records service.
    probes.recordedClassNames.clear();
    Class<?> runnerClass = loader.loadClass(fixtureRunnerName);
    Object runner = runnerClass.getDeclaredConstructor().newInstance();
    Method runMethod = runnerClass.getDeclaredMethod("runInsideAnonymousConstructor", serviceClass);
    assertEquals("svc-42", runMethod.invoke(runner, service));
    assertTrue(
        probes.recordedClassNames.contains(serviceName),
        "Method exercised inside an anonymous fixture constructor must still be recorded"
    );
    // 9. ScalaTest fixture-context constructor reading a field owned by another class still
    // records the field owner (so TIA does not skip the test when the field owner changes).
    probes.recordedClassNames.clear();
    Method readFieldInFixture =
        runnerClass.getDeclaredMethod("readExternalFieldInsideAnonymousConstructor");
    readFieldInFixture.invoke(runner);
    assertTrue(
        probes.recordedClassNames.contains(JavaSampleService.class.getName()),
        "External field read inside an anonymous fixture constructor must record the field owner"
    );
    assertFalse(
        probes.recordedClassNames
          .stream()
          .anyMatch(name -> name.contains("$anon$")),
        "Anonymous fixture constructor class itself must not be recorded when excluded"
    );
  }

  private static TransformingClassLoader newLoader(boolean excludeConstructors) {
    Predicate<String> filter = className -> className.startsWith(PACKAGE_PREFIX);
    CoverageClassTransformer transformer = new CoverageClassTransformer(filter, excludeConstructors);
    return new TransformingClassLoader(
        CoverageClassTransformerTest.class.getClassLoader(),
        transformer
    );
  }

  public static class JavaSampleService {
    public static final Object STATIC_TOKEN = new Object();

    static {
      // Static initializer exercises <clinit>
      STATIC_TOKEN.hashCode();
    }

    private final int value;

    public JavaSampleService() {
      this.value = 42;
    }

    public int compute() {
      return value;
    }
  }

  public static class JavaSampleCaller {
    public static Object readStaticToken() {
      return JavaSampleService.STATIC_TOKEN;
    }
  }

  public static class JavaFieldReadingConstructor {
    public final Object capturedToken;

    public JavaFieldReadingConstructor() {
      this.capturedToken = JavaSampleService.STATIC_TOKEN;
    }
  }

  private static final class RecordingProbes implements CoverageProbes {
    final Set<String> recordedClassNames = new HashSet<>();

    @Override
    public void record(Class<?> clazz) {
      recordedClassNames.add(clazz.getName());
    }

    @Override
    public void record(Class<?> clazz, long classId, int probeId) {
      recordedClassNames.add(clazz.getName());
    }

    @Override
    public void recordNonCodeResource(String absolutePath) {}
  }

  private static final class TransformingClassLoader extends ClassLoader {
    private final CoverageClassTransformer transformer;

    TransformingClassLoader(ClassLoader parent, CoverageClassTransformer transformer) {
      super(parent);
      this.transformer = transformer;
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
      String internalName = name.replace('.', '/');
      if (internalName.startsWith(PACKAGE_PREFIX)
          && !name.equals(CoverageClassTransformerTest.class.getName())
          && !name.startsWith(CoverageClassTransformerTest.class.getName() + "$RecordingProbes")
          && !name.startsWith(
              CoverageClassTransformerTest.class.getName() + "$TransformingClassLoader"
      )) {
        synchronized (getClassLoadingLock(name)) {
          Class<?> loaded = findLoadedClass(name);
          if (loaded == null) {
            byte[] original = readClassBytes(internalName);
            byte[] transformed = transformer.transform(this, internalName, null, null, original);
            byte[] toDefine = transformed != null ? transformed : original;
            loaded = defineClass(name, toDefine, 0, toDefine.length);
          }
          if (resolve) {
            resolveClass(loaded);
          }
          return loaded;
        }
      }
      return super.loadClass(name, resolve);
    }

    private byte[] readClassBytes(String internalName) throws ClassNotFoundException {
      try (InputStream is = getParent().getResourceAsStream(internalName + ".class")) {
        if (is == null) {
          throw new ClassNotFoundException(internalName);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        IOUtils.readFully(is, out);
        return out.toByteArray();
      } catch (IOException e) {
        throw new ClassNotFoundException(internalName, e);
      }
    }
  }
}
