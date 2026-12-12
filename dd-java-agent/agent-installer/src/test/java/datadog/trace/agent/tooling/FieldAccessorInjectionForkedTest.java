package datadog.trace.agent.tooling;

import static net.bytebuddy.matcher.ElementMatchers.none;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

import datadog.instrument.classinject.ClassInjector;
import datadog.trace.agent.tooling.bytebuddy.SharedTypePools;
import datadog.trace.agent.tooling.bytebuddy.memoize.MemoizedMatchers;
import datadog.trace.agent.tooling.bytebuddy.outline.TypePoolFacade;
import datadog.trace.agent.tooling.muzzle.ReferenceMatcher;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.util.Collections;
import java.util.EnumSet;
import net.bytebuddy.agent.ByteBuddyAgent;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.dynamic.loading.ByteArrayClassLoader;
import org.junit.jupiter.api.Test;

/**
 * An accessor interface that isn't on the bootstrap class path is injected into the instrumented
 * class's loader by {@code installFieldAccessors}, with nothing declared: the target class here is
 * defined by a loader that can't see the test's classes, so it can only implement the interface if
 * it was injected.
 */
class FieldAccessorInjectionForkedTest {

  private static final String TARGET_CLASS_NAME =
      "datadog.trace.agent.tooling.FieldAccessorInjectionForkedTest$Target";
  private static final String COVARIANT_TARGET_CLASS_NAME =
      "datadog.trace.agent.tooling.FieldAccessorInjectionForkedTest$CovariantTarget";

  /** The accessor interface, a class of the "module" rather than of agent-bootstrap. */
  public interface TargetFields {
    String $$DD$$__name();
  }

  /**
   * The library class; never referenced as a class literal, so the test's loader never loads it.
   */
  public static class Target {
    private final String name;

    public Target(String name) {
      this.name = name;
    }
  }

  /** A wider getter, which {@code NarrowFields} redeclares. */
  public interface WideFields {
    Object $$DD$$__name();
  }

  /** An accessor interface with a superinterface of the module: both must be injected. */
  public interface NarrowFields extends WideFields {
    @Override
    String $$DD$$__name();
  }

  /** Another library class, never referenced as a class literal. */
  public static class CovariantTarget {
    private final String name;

    public CovariantTarget(String name) {
      this.name = name;
    }
  }

  @Test
  void injectsTheAccessorInterfaceIntoTheInstrumentedClassesLoader() throws Exception {
    Instrumentation instrumentation = ByteBuddyAgent.install();
    ClassInjector.enableClassInjection(instrumentation); // as the agent does at startup
    ClassFileTransformer transformer =
        installTransformer(
            instrumentation, new AccessorModule(TARGET_CLASS_NAME, TargetFields.class));
    try {
      Class<?> target = loadIsolated(TARGET_CLASS_NAME);

      assertEquals(1, target.getInterfaces().length);
      Class<?> injected = target.getInterfaces()[0];
      assertEquals(TargetFields.class.getName(), injected.getName());
      assertSame(target.getClassLoader(), injected.getClassLoader());
      assertNotSame(TargetFields.class, injected);
      Object instance = target.getConstructor(String.class).newInstance("n");
      assertEquals("n", injected.getMethod("$$DD$$__name").invoke(instance));

      // the class implements the injected copy of the marker, not the module's: retransforming
      // must still find it, or the transformation would drop the interface and the JVM would
      // reject the change
      instrumentation.retransformClasses(target);
      assertSame(injected, target.getInterfaces()[0]);
      assertEquals("n", injected.getMethod("$$DD$$__name").invoke(instance));
    } finally {
      instrumentation.removeTransformer(transformer);
    }
  }

  @Test
  void injectsTheAccessorsSuperinterfacesToo() throws Exception {
    Instrumentation instrumentation = ByteBuddyAgent.install();
    ClassInjector.enableClassInjection(instrumentation);
    ClassFileTransformer transformer =
        installTransformer(
            instrumentation, new AccessorModule(COVARIANT_TARGET_CLASS_NAME, NarrowFields.class));
    try {
      Class<?> target = loadIsolated(COVARIANT_TARGET_CLASS_NAME);

      Class<?> narrow = target.getInterfaces()[0];
      assertEquals(NarrowFields.class.getName(), narrow.getName());
      Class<?> wide = narrow.getInterfaces()[0];
      assertEquals(WideFields.class.getName(), wide.getName());
      assertSame(target.getClassLoader(), wide.getClassLoader());
      Object instance = target.getConstructor(String.class).newInstance("n");
      assertEquals("n", narrow.getMethod("$$DD$$__name").invoke(instance));
      assertEquals("n", wide.getMethod("$$DD$$__name").invoke(instance));
    } finally {
      instrumentation.removeTransformer(transformer);
    }
  }

  /** Loads {@code className} in a loader whose parent is the bootstrap loader. */
  private static Class<?> loadIsolated(String className) throws Exception {
    // the module's accessor interfaces aren't visible to it, so they can only come from injection
    ClassLoader isolated =
        new ByteArrayClassLoader(null, Collections.singletonMap(className, classBytes(className)));
    return isolated.loadClass(className);
  }

  private static byte[] classBytes(String className) throws IOException {
    String resource = className.replace('.', '/') + ".class";
    try (InputStream in =
        FieldAccessorInjectionForkedTest.class.getClassLoader().getResourceAsStream(resource)) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buffer = new byte[4096];
      for (int n; (n = in.read(buffer)) > 0; ) {
        out.write(buffer, 0, n);
      }
      return out.toByteArray();
    }
  }

  private static ClassFileTransformer installTransformer(
      Instrumentation instrumentation, InstrumenterModule module) {
    TypePoolFacade.registerAsSupplier();
    MemoizedMatchers.registerAsSupplier();

    InstrumenterIndex instrumenterIndex = InstrumenterIndex.readIndex();
    InstrumenterState.initialize(instrumenterIndex.instrumentationCount());
    CombiningTransformerBuilder transformerBuilder =
        new CombiningTransformerBuilder(
            new AgentBuilder.Default()
                .disableClassFormatChanges()
                .with(AgentBuilder.RedefinitionStrategy.RETRANSFORMATION)
                .ignore(none()),
            instrumenterIndex,
            EnumSet.of(InstrumenterModule.TargetSystem.TRACING),
            false);
    transformerBuilder.applyInstrumentation(module);
    InstrumenterState.resetDefaultState();

    ClassFileTransformer transformer = transformerBuilder.installOn(instrumentation);
    SharedTypePools.endInstall();
    return transformer;
  }

  private static final class AccessorModule extends InstrumenterModule.Tracing
      implements Instrumenter.ForSingleType, Instrumenter.WithStructuralChange {

    private final String targetClassName;
    private final Class<?> accessorInterface;

    private AccessorModule(String targetClassName, Class<?> accessorInterface) {
      super("field-accessor-injection-test");
      this.targetClassName = targetClassName;
      this.accessorInterface = accessorInterface;
    }

    @Override
    public String instrumentedType() {
      return targetClassName;
    }

    @Override
    public void typeAdvice(TypeTransformer transformer) {
      transformer.installFieldAccessors(accessorInterface);
    }

    @Override
    public Class<?> structuralChangeMarker() {
      return accessorInterface;
    }

    public static class Muzzle {
      public static ReferenceMatcher create() {
        return ReferenceMatcher.NO_REFERENCES;
      }
    }
  }
}
