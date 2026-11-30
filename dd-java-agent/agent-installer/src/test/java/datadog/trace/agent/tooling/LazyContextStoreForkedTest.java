package datadog.trace.agent.tooling;

import static net.bytebuddy.matcher.ElementMatchers.none;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.instrument.fieldinject.KeyWithValue;
import datadog.trace.agent.tooling.bytebuddy.SharedTypePools;
import datadog.trace.agent.tooling.bytebuddy.memoize.MemoizedMatchers;
import datadog.trace.agent.tooling.bytebuddy.outline.TypePoolFacade;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.util.Collections;
import java.util.EnumSet;
import net.bytebuddy.agent.ByteBuddyAgent;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.dynamic.loading.ByteArrayClassLoader;
import org.junit.jupiter.api.Test;

/**
 * A lazily loaded module's context stores are set up from the index at startup, so a key class that
 * loads before the module (here, a module that never loads) still gets its context field, as it
 * would with the module loaded eagerly.
 */
class LazyContextStoreForkedTest {

  private static final String PREFIX = "datadog.trace.agent.tooling.LazyContextStoreForkedTest$";
  private static final String DISABLED_INTEGRATION = "lazy-store-disabled";

  static {
    // read live by InstrumenterConfig, so it applies to the module registered below
    System.setProperty("dd.integration." + DISABLED_INTEGRATION + ".enabled", "false");
  }

  /** Key classes, never referenced as class literals, so the test's loader never loads them. */
  public static class EnabledKey {}

  public static class DisabledKey {}

  public static class InactiveKey {}

  @Test
  void injectsTheStoreFieldWithoutLoadingTheModule() throws Exception {
    Class<?> key = loadWithLazyStore("lazy-store-enabled", PREFIX + "EnabledKey");

    assertTrue(KeyWithValue.class.isAssignableFrom(key));
    assertTrue(hasContextField(key));
  }

  @Test
  void skipsTheStoresOfADisabledModule() throws Exception {
    Class<?> key = loadWithLazyStore(DISABLED_INTEGRATION, PREFIX + "DisabledKey");

    assertFalse(KeyWithValue.class.isAssignableFrom(key));
    assertFalse(hasContextField(key));
  }

  @Test
  void activatesTheStoresOnlyWhereTheModulesTypesAre() throws Exception {
    Class<?> key =
        loadWithLazyStore("lazy-store-inactive", PREFIX + "InactiveKey", "com.example.Absent");

    assertFalse(KeyWithValue.class.isAssignableFrom(key));
  }

  /**
   * Installs a transformer with one lazy module, declaring a store keyed by {@code keyClassName},
   * then loads that key class in a loader of its own.
   */
  private static Class<?> loadWithLazyStore(
      String integrationName, String keyClassName, String... activationTypes) throws Exception {
    Instrumentation instrumentation = ByteBuddyAgent.install();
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
    // as recorded by the index for a module that is never matched, so never loaded
    transformerBuilder.registerLazyModule(
        new InstrumenterIndex.LazyModule(
            instrumenterIndex.instrumentationCount(),
            "com.example.NeverLoadedModule",
            instrumenterIndex.transformationCount(),
            1,
            new InstrumenterIndex.LazyContextStores(
                new String[] {integrationName},
                new String[] {keyClassName},
                new String[] {"java.lang.String"},
                activationTypes)));
    InstrumenterState.resetDefaultState();

    ClassFileTransformer transformer = transformerBuilder.installOn(instrumentation);
    SharedTypePools.endInstall();
    try {
      // child-first, so the key class comes from these bytes while KeyWithValue resolves as usual
      ClassLoader loader =
          new ByteArrayClassLoader.ChildFirst(
              LazyContextStoreForkedTest.class.getClassLoader(),
              Collections.singletonMap(keyClassName, classBytes(keyClassName)));
      return loader.loadClass(keyClassName);
    } finally {
      instrumentation.removeTransformer(transformer);
    }
  }

  private static boolean hasContextField(Class<?> type) {
    for (Field field : type.getDeclaredFields()) {
      if (field.getName().startsWith("__datadogContext$")) {
        return true;
      }
    }
    return false;
  }

  private static byte[] classBytes(String className) throws IOException {
    String resource = className.replace('.', '/') + ".class";
    try (InputStream in =
        LazyContextStoreForkedTest.class.getClassLoader().getResourceAsStream(resource)) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buffer = new byte[4096];
      for (int n; (n = in.read(buffer)) > 0; ) {
        out.write(buffer, 0, n);
      }
      return out.toByteArray();
    }
  }
}
