package datadog.trace.agent.tooling;

import static datadog.trace.agent.tooling.InstrumenterIndex.contextStoreActivationTypes;
import static datadog.trace.agent.tooling.InstrumenterIndex.decodeModuleHasLazyContextStores;
import static datadog.trace.agent.tooling.InstrumenterIndex.decodeModuleLazyLoadable;
import static datadog.trace.agent.tooling.InstrumenterIndex.decodeModuleNeedsEarlyLoad;
import static datadog.trace.agent.tooling.InstrumenterIndex.encodeModuleFlags;
import static datadog.trace.agent.tooling.InstrumenterIndex.isLazyLoadable;
import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.agent.tooling.bytebuddy.matcher.HierarchyMatchers;
import datadog.trace.agent.tooling.bytebuddy.matcher.MemoizedMarkers;
import datadog.trace.config.inversion.ConfigHelper;
import datadog.trace.config.inversion.ConfigHelper.StrictnessPolicy;
import datadog.trace.test.util.DDJavaSpecification;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;
import net.bytebuddy.matcher.ElementMatchers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class InstrumenterIndexTest extends DDJavaSpecification {

  private static final InstrumenterModule UNKNOWN_INSTRUMENTATION =
      new InstrumenterModule("unknown") {};

  private static final Instrumenter UNKNOWN_TRANSFORMATION = new Instrumenter() {};

  private static StrictnessPolicy previousStrictnessPolicy;

  @BeforeAll
  static void setupSpec() {
    previousStrictnessPolicy = ConfigHelper.get().configInversionStrictFlag();
    ConfigHelper.get().setConfigInversionStrict(StrictnessPolicy.TEST);
  }

  @AfterAll
  static void cleanupSpec() {
    ConfigHelper.get().setConfigInversionStrict(previousStrictnessPolicy);
  }

  @Test
  void indexKeepsTrackOfInstrumentationAndTransformationIds() {
    // when
    InstrumenterIndex index = InstrumenterIndex.buildIndex();

    // then
    assertEquals(4, index.instrumentationCount());
    assertEquals(8, index.transformationCount());

    assertEquals(-1, index.instrumentationId(UNKNOWN_INSTRUMENTATION));
    assertEquals(-1, index.transformationId(UNKNOWN_TRANSFORMATION));

    Iterator<InstrumenterModule> moduleIterator = index.modules().iterator();

    assertTrue(moduleIterator.hasNext());

    // module with order=-100 is applied first
    InstrumenterModule firstModule = moduleIterator.next();
    assertEquals("TestIndexFirstModule", firstModule.getClass().getSimpleName());
    assertEquals(-100, firstModule.order());
    assertEquals(0, index.instrumentationId(firstModule));

    assertTrue(moduleIterator.hasNext());

    // multi-module declares several transformations
    InstrumenterModule multiModule = moduleIterator.next();
    assertEquals("TestIndexMultiModule", multiModule.getClass().getSimpleName());
    assertEquals(1, index.instrumentationId(multiModule));

    Iterator<Instrumenter> multiIterator = multiModule.typeInstrumentations().iterator();
    assertEquals(-1, index.transformationId(UNKNOWN_TRANSFORMATION));
    assertEquals(1, index.transformationId(multiIterator.next()));
    assertEquals(2, index.transformationId(multiIterator.next()));
    assertEquals(-1, index.transformationId(UNKNOWN_TRANSFORMATION));
    assertEquals(3, index.transformationId(multiIterator.next()));
    assertEquals(-1, index.transformationId(UNKNOWN_TRANSFORMATION));
    assertEquals(4, index.transformationId(multiIterator.next()));
    assertEquals(5, index.transformationId(multiIterator.next()));
    assertEquals(-1, index.transformationId(UNKNOWN_TRANSFORMATION));
    assertFalse(multiIterator.hasNext());

    assertEquals(-1, index.instrumentationId(UNKNOWN_INSTRUMENTATION));
    assertEquals(-1, index.transformationId(UNKNOWN_TRANSFORMATION));

    assertTrue(moduleIterator.hasNext());

    // self-module just declares itself as a transformation
    InstrumenterModule selfModule = moduleIterator.next();
    assertEquals("TestIndexSelfModule", selfModule.getClass().getSimpleName());
    assertEquals(2, index.instrumentationId(selfModule));

    Iterator<Instrumenter> selfIterator = selfModule.typeInstrumentations().iterator();
    assertEquals(6, index.transformationId(selfIterator.next()));
    assertFalse(selfIterator.hasNext());

    assertTrue(moduleIterator.hasNext());

    // module with order=100 is applied last
    InstrumenterModule lastModule = moduleIterator.next();
    assertEquals("TestIndexLastModule", lastModule.getClass().getSimpleName());
    assertEquals(100, lastModule.order());
    assertEquals(3, index.instrumentationId(lastModule));

    assertFalse(moduleIterator.hasNext());

    assertEquals(-1, index.instrumentationId(UNKNOWN_INSTRUMENTATION));
    assertEquals(-1, index.transformationId(UNKNOWN_TRANSFORMATION));
  }

  @Test
  void javaModuleOpenProviderOnlyModuleGetsNeedsEarlyLoadFlag() {
    // given
    TestJpmsOnlyModule jpmsOnlyModule = new TestJpmsOnlyModule();

    // when
    byte flags = encodeModuleFlags(jpmsOnlyModule, false);

    // then
    assertTrue(decodeModuleNeedsEarlyLoad(flags));
  }

  @Test
  void moduleMatchingOnlyKnownTypesIsLazyLoadable() {
    InstrumenterModule module = new TestModule(new SingleTypeMember(), new KnownTypesMember());

    assertTrue(isLazyLoadable(module, false));
    assertTrue(decodeModuleLazyLoadable(encodeModuleFlags(module, false)));
  }

  @Test
  void moduleWithHierarchyMemberIsNotLazyLoadable() {
    InstrumenterModule module = new TestModule(new SingleTypeMember(), new HierarchyMember());

    assertFalse(isLazyLoadable(module, false));
    assertFalse(decodeModuleLazyLoadable(encodeModuleFlags(module, false)));
  }

  @Test
  void moduleWithContextStoreIsLazyLoadable() {
    InstrumenterModule module = new StoreModule(new SingleTypeMember());

    assertTrue(isLazyLoadable(module, false));
    byte flags = encodeModuleFlags(module, false);
    assertTrue(decodeModuleLazyLoadable(flags));
    assertTrue(decodeModuleHasLazyContextStores(flags));
  }

  @Test
  void moduleWithoutContextStoreHasNoLazyContextStores() {
    byte flags = encodeModuleFlags(new TestModule(new SingleTypeMember()), false);

    assertTrue(decodeModuleLazyLoadable(flags));
    assertFalse(decodeModuleHasLazyContextStores(flags));
  }

  @Test
  void moduleWithContextStoreAndItsOwnEnablementIsNotLazyLoadable() {
    // the index can't tell where these modules' stores apply without running their code
    InstrumenterModule ownClassLoaderMatcher =
        new StoreModule(new SingleTypeMember()) {
          @Override
          public ElementMatcher.Junction<ClassLoader> classLoaderMatcher() {
            return ElementMatchers.any();
          }
        };
    InstrumenterModule ownDefaultEnabled =
        new StoreModule(new SingleTypeMember()) {
          @Override
          protected boolean defaultEnabled() {
            return false;
          }
        };
    InstrumenterModule ownIsEnabled =
        new StoreModule(new SingleTypeMember()) {
          @Override
          public boolean isEnabled() {
            return true;
          }
        };

    assertFalse(isLazyLoadable(ownClassLoaderMatcher, false));
    assertFalse(isLazyLoadable(ownDefaultEnabled, false));
    assertFalse(isLazyLoadable(ownIsEnabled, false));
  }

  @Test
  void moduleWithoutContextStoreMayHaveItsOwnEnablement() {
    InstrumenterModule module =
        new TestModule(new SingleTypeMember()) {
          @Override
          public ElementMatcher.Junction<ClassLoader> classLoaderMatcher() {
            return ElementMatchers.any();
          }
        };

    assertTrue(isLazyLoadable(module, false));
  }

  @Test
  void contextStoresActivateWhereTheMembersTypesAre() {
    InstrumenterModule module = new StoreModule(new SingleTypeMember(), new KnownTypesMember());

    assertEquals(
        asList("com.example.Single", "com.example.A", "com.example.B"),
        new ArrayList<>(contextStoreActivationTypes(module)));
  }

  @Test
  void contextStoresOfABootstrapMemberActivateEverywhere() {
    InstrumenterModule module = new StoreModule(new SingleTypeMember(), new BootstrapMember());

    assertNull(contextStoreActivationTypes(module));
  }

  @Test
  void indexRecordsALazyModulesContextStores() {
    InstrumenterModule eager = new TestModule(new HierarchyMember());
    InstrumenterModule withStores = new StoreModule(new SingleTypeMember(), new KnownTypesMember());
    InstrumenterModule bootstrapStores = new StoreModule(new BootstrapMember());
    InstrumenterModule lazy = new TestModule(new KnownTypesMember());
    InstrumenterModule lastEager = new TestModule(new HierarchyMember(), new HierarchyMember());
    InstrumenterIndex index =
        InstrumenterIndex.buildIndex(asList(eager, withStores, bootstrapStores, lazy, lastEager));

    index.deferLazyModules();
    for (InstrumenterModule ignored : index.modules()) {
      // iterating records the lazy modules (these test modules can't be built by name)
    }

    Map<Integer, InstrumenterIndex.LazyModule> lazyModules = index.lazyModules();
    assertEquals(3, lazyModules.size());
    assertEquals(7, index.transformationCount());
    // ids stay in step past the context stores recorded between modules
    assertEquals(1, lazyModules.get(1).firstTransformationId);
    assertEquals(2, lazyModules.get(1).transformationCount);
    assertEquals(3, lazyModules.get(2).firstTransformationId);
    assertEquals(4, lazyModules.get(3).firstTransformationId);
    assertEquals(lazy.getClass().getName(), lazyModules.get(3).moduleName);

    InstrumenterIndex.LazyContextStores stores = lazyModules.get(1).contextStores;
    assertArrayEquals(
        new String[] {"lazy-store-test", "lazy-store-alias"}, stores.integrationNames);
    assertArrayEquals(new String[] {"java.lang.Runnable", "com.example.Key"}, stores.keyClassNames);
    assertArrayEquals(
        new String[] {"java.lang.Object", "com.example.Value"}, stores.contextClassNames);
    assertArrayEquals(
        new String[] {"com.example.Single", "com.example.A", "com.example.B"},
        stores.activationTypes);
    // no activation types: any class loader
    assertArrayEquals(new String[0], lazyModules.get(2).contextStores.activationTypes);
    assertNull(lazyModules.get(3).contextStores);
  }

  /** Matchers as the index generator builds them: memoized ones are marked. */
  private static final HierarchyMatchers.Supplier MARKED = MemoizedMarkers.supplier();

  /** Narrows its known type with a structure matcher that is memoized at runtime. */
  static class StructureMember extends SingleTypeMember implements Instrumenter.WithTypeStructure {
    @Override
    public ElementMatcher<TypeDescription> structureMatcher() {
      return MARKED.declaresField(ElementMatchers.named("state"));
    }
  }

  /** Advises methods found through a memoized super-method matcher. */
  static class SuperMethodMember extends SingleTypeMember implements Instrumenter.HasMethodAdvice {
    @Override
    public void methodAdvice(MethodTransformer transformer) {
      transformer.applyAdvice(
          ElementMatchers.isMethod().and(MARKED.hasSuperMethod(ElementMatchers.named("run"))),
          "com.example.Advice");
    }
  }

  /** Advises methods with plain, unmemoized matchers. */
  static class PlainAdviceMember extends SingleTypeMember implements Instrumenter.HasMethodAdvice {
    @Override
    public void methodAdvice(MethodTransformer transformer) {
      transformer.applyAdvice(ElementMatchers.named("run"), "com.example.Advice");
    }
  }

  @Test
  void moduleMatchingWithMemoizedMatchersIsNotLazyLoadable() {
    // a type can be memoized (as a supertype) before a lazily loaded module creates these
    assertFalse(isLazyLoadable(new TestModule(new StructureMember()), false));
    assertFalse(isLazyLoadable(new TestModule(new SuperMethodMember()), false));
    assertTrue(isLazyLoadable(new TestModule(new PlainAdviceMember()), false));
  }

  @Test
  void memoizedMatchersAreFoundInsideCombinations() {
    assertTrue(
        MemoizedMarkers.containsMemoized(
            ElementMatchers.named("x").and(ElementMatchers.not(MARKED.concreteClass()))));
    assertFalse(
        MemoizedMarkers.containsMemoized(
            ElementMatchers.named("x").and(ElementMatchers.isPublic())));
  }

  @Test
  void moduleWithAdviceOverridesIsNotLazyLoadable() {
    assertFalse(isLazyLoadable(new TestModule(new SingleTypeMember()), true));
  }

  @Test
  void moduleWithoutMembersIsNotLazyLoadable() {
    assertFalse(isLazyLoadable(new TestModule(), false));
  }

  @Test
  void earlyLoadModuleIsNotLazyLoadable() {
    assertFalse(isLazyLoadable(new TestJpmsOnlyModule(), false));
  }

  static class TestModule extends InstrumenterModule {
    private final List<Instrumenter> members;

    TestModule(Instrumenter... members) {
      super("lazy-test");
      this.members = asList(members);
    }

    @Override
    public List<Instrumenter> typeInstrumentations() {
      return members;
    }
  }

  /** A module with two context stores and default enablement, under two integration names. */
  static class StoreModule extends InstrumenterModule {
    private final List<Instrumenter> members;

    StoreModule(Instrumenter... members) {
      super("lazy-store-test", "lazy-store-alias");
      this.members = asList(members);
    }

    @Override
    public List<Instrumenter> typeInstrumentations() {
      return members;
    }

    @Override
    public Map<String, String> contextStore() {
      Map<String, String> stores = new LinkedHashMap<>();
      stores.put("java.lang.Runnable", "java.lang.Object");
      stores.put("com.example.Key", "com.example.Value");
      return stores;
    }
  }

  static class BootstrapMember
      implements Instrumenter, Instrumenter.ForSingleType, Instrumenter.ForBootstrap {
    @Override
    public String instrumentedType() {
      return "java.lang.Thread";
    }
  }

  static class SingleTypeMember implements Instrumenter, Instrumenter.ForSingleType {
    @Override
    public String instrumentedType() {
      return "com.example.Single";
    }
  }

  static class KnownTypesMember implements Instrumenter, Instrumenter.ForKnownTypes {
    @Override
    public String[] knownMatchingTypes() {
      return new String[] {"com.example.A", "com.example.B"};
    }
  }

  static class HierarchyMember implements Instrumenter, Instrumenter.ForTypeHierarchy {
    @Override
    public String hierarchyMarkerType() {
      return null;
    }

    @Override
    public ElementMatcher<TypeDescription> hierarchyMatcher() {
      return ElementMatchers.none();
    }
  }

  static class TestJpmsOnlyModule extends InstrumenterModule implements JavaModuleOpenProvider {
    TestJpmsOnlyModule() {
      super("jpms-test-only");
    }

    @Override
    public Collection<String> triggerClasses() {
      return emptyList();
    }
  }
}
