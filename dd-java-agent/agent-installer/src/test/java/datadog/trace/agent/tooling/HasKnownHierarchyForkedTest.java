package datadog.trace.agent.tooling;

import static datadog.trace.agent.tooling.bytebuddy.matcher.HierarchyMatchers.implementsInterface;
import static datadog.trace.api.instrumentation.InstrumentationConfig.INSTRUMENTATION_CONFIG_DESC;
import static java.util.Collections.singletonList;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.none;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.test.TestConfigs;
import datadog.trace.agent.tooling.bytebuddy.SharedTypePools;
import datadog.trace.agent.tooling.bytebuddy.memoize.MemoizedMatchers;
import datadog.trace.agent.tooling.bytebuddy.outline.TypePoolFacade;
import datadog.trace.agent.tooling.muzzle.ReferenceMatcher;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.util.EnumSet;
import java.util.List;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.agent.ByteBuddyAgent;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.description.modifier.Ownership;
import net.bytebuddy.description.modifier.Visibility;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.dynamic.DynamicType;
import net.bytebuddy.dynamic.loading.ClassLoadingStrategy;
import net.bytebuddy.implementation.FixedValue;
import net.bytebuddy.matcher.ElementMatcher;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class HasKnownHierarchyForkedTest {
  private static final String KNOWN_TYPE = "matching.Known";
  private static final String BOTH_TYPE = "matching.Both";

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void matchesKnownNamesAndHierarchy(boolean markerAvailable) throws Exception {
    assertMatching(new KnownHierarchy(markerAvailable), markerAvailable);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void honorsLegacyShortcut(boolean onlyKnownTypes) throws Exception {
    assertMatching(new ShortcutHierarchy(onlyKnownTypes), !onlyKnownTypes);
  }

  private void assertMatching(Instrumenter member, boolean hierarchyEnabled) throws Exception {
    ClassLoader loader = getClass().getClassLoader();
    Instrumentation instrumentation = ByteBuddyAgent.install();
    TypePoolFacade.registerAsSupplier();
    MemoizedMatchers.registerAsSupplier();
    InstrumenterIndex index = InstrumenterIndex.readIndex();
    InstrumenterState.initialize(index.instrumentationCount());
    CombiningTransformerBuilder builder =
        new CombiningTransformerBuilder(
            new AgentBuilder.Default().disableClassFormatChanges().ignore(none()),
            index,
            TestConfigs.create(INSTRUMENTATION_CONFIG_DESC),
            EnumSet.of(InstrumenterModule.TargetSystem.TRACING),
            false);
    builder.applyInstrumentation(new TestModule(member));
    InstrumenterState.resetDefaultState();
    ClassFileTransformer transformer = builder.installOn(instrumentation);
    SharedTypePools.endInstall();
    try {
      assertTrue(isInstrumented(KNOWN_TYPE, false, loader));
      assertTrue(isInstrumented(BOTH_TYPE, true, loader));
      assertEquals(hierarchyEnabled, isInstrumented("matching.Hierarchy", true, loader));
      assertFalse(isInstrumented("matching.Unrelated", false, loader));
    } finally {
      instrumentation.removeTransformer(transformer);
    }
  }

  private boolean isInstrumented(String name, boolean hierarchy, ClassLoader loader)
      throws Exception {
    DynamicType.Builder<?> builder = new ByteBuddy().subclass(Object.class).name(name);
    if (hierarchy) {
      builder = builder.implement(HierarchyMarker.class);
    }
    Class<?> target =
        builder
            .defineMethod("instrumented", boolean.class, Visibility.PUBLIC, Ownership.STATIC)
            .intercept(FixedValue.value(false))
            .make()
            .load(loader, ClassLoadingStrategy.Default.WRAPPER)
            .getLoaded();
    return (boolean) target.getMethod("instrumented").invoke(null);
  }

  public interface HierarchyMarker {}

  private abstract static class MatchingInstrumenter
      implements Instrumenter.ForKnownTypes,
          Instrumenter.ForTypeHierarchy,
          Instrumenter.HasTypeAdvice {
    @Override
    public String[] knownMatchingTypes() {
      return new String[] {KNOWN_TYPE, BOTH_TYPE};
    }

    @Override
    public String hierarchyMarkerType() {
      return HierarchyMarker.class.getName();
    }

    @Override
    public ElementMatcher<TypeDescription> hierarchyMatcher() {
      return implementsInterface(named(HierarchyMarker.class.getName()));
    }

    @Override
    public void typeAdvice(TypeTransformer transformer) {
      transformer.applyAdvice((builder, type, loader, module, domain) ->
          builder.method(named("instrumented")).intercept(FixedValue.value(true)));
    }
  }

  private static final class KnownHierarchy extends MatchingInstrumenter
      implements Instrumenter.HasKnownHierarchy {
    private final boolean markerAvailable;

    private KnownHierarchy(boolean markerAvailable) {
      this.markerAvailable = markerAvailable;
    }

    @Override
    public String hierarchyMarkerType() {
      return markerAvailable ? super.hierarchyMarkerType() : "matching.MissingMarker";
    }
  }

  private static final class ShortcutHierarchy extends MatchingInstrumenter
      implements Instrumenter.CanShortcutTypeMatching {
    private final boolean onlyKnownTypes;

    private ShortcutHierarchy(boolean onlyKnownTypes) {
      this.onlyKnownTypes = onlyKnownTypes;
    }

    @Override
    public boolean onlyMatchKnownTypes() {
      return onlyKnownTypes;
    }
  }

  private static final class TestModule extends InstrumenterModule.Tracing {
    private final Instrumenter member;

    private TestModule(Instrumenter member) {
      super("known-hierarchy-test");
      this.member = member;
    }

    @Override
    public List<Instrumenter> typeInstrumentations() {
      return singletonList(member);
    }

    public static class Muzzle {
      public static ReferenceMatcher create() {
        return ReferenceMatcher.NO_REFERENCES;
      }
    }
  }
}
