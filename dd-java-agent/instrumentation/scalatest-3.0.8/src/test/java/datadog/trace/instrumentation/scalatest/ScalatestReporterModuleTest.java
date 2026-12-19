package datadog.trace.instrumentation.scalatest;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static java.util.Arrays.asList;
import static java.util.Collections.singletonList;
import static net.bytebuddy.matcher.ElementMatchers.isBridge;
import static net.bytebuddy.matcher.ElementMatchers.isSynthetic;
import static net.bytebuddy.matcher.ElementMatchers.not;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import datadog.trace.agent.tooling.Instrumenter;
import java.util.ArrayList;
import java.util.List;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.modifier.MethodManifestation;
import net.bytebuddy.description.modifier.SynchronizationState;
import net.bytebuddy.description.modifier.SyntheticState;
import net.bytebuddy.description.modifier.Visibility;
import net.bytebuddy.description.type.TypeDefinition;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.dynamic.scaffold.MethodGraph;
import net.bytebuddy.implementation.StubMethod;
import net.bytebuddy.matcher.ElementMatcher;
import org.junit.jupiter.api.Test;
import org.scalatest.events.Event;

class ScalatestReporterModuleTest {

  @Test
  void advisedMethodsArePresentInDeclaredMethodGraphAndNotIgnored() throws ClassNotFoundException {
    ScalatestReporterModule module = new ScalatestReporterModule();
    ElementMatcher<? super MethodDescription> ignoreMatcher = module.methodIgnoreMatcher();

    List<Instrumenter> instrumentations = module.typeInstrumentations();
    assertFalse(instrumentations.isEmpty());

    for (Instrumenter instrumentation : instrumentations) {
      List<String> targetTypeNames = targetTypeNames(instrumentation);
      assertFalse(targetTypeNames.isEmpty());

      List<ElementMatcher<? super MethodDescription>> adviceMatchers = new ArrayList<>();
      ((Instrumenter.HasMethodAdvice) instrumentation)
          .methodAdvice(
              (matcher, adviceName, additionalAdviceNames) -> adviceMatchers.add(matcher));
      assertFalse(adviceMatchers.isEmpty());

      for (String typeName : targetTypeNames) {
        TypeDescription typeDescription = TypeDescription.ForLoadedType.of(Class.forName(typeName));
        for (ElementMatcher<? super MethodDescription> adviceMatcher : adviceMatchers) {
          List<MethodDescription> matched =
              findAdvisableMatches(typeDescription, ignoreMatcher, adviceMatcher);
          assertEquals(
              1,
              matched.size(),
              typeName
                  + " must have exactly one non-ignored advisable method matching "
                  + adviceMatcher
                  + ", found: "
                  + matched);
        }
      }
    }
  }

  @Test
  void sortingReporterAdvisesApplyOnScala2AndDoApplyOnScala3() throws ClassNotFoundException {
    ScalatestReporterModule module = new ScalatestReporterModule();
    ElementMatcher<? super MethodDescription> ignoreMatcher = module.methodIgnoreMatcher();

    SortingReporterInstrumentation instrumentation = new SortingReporterInstrumentation();
    List<ElementMatcher<? super MethodDescription>> dispatchMatchers = new ArrayList<>();
    instrumentation.methodAdvice((matcher, adviceName, additionalAdviceNames) -> {
      if (adviceName.endsWith("DispatchEventAdvice")) {
        dispatchMatchers.add(matcher);
      }
    });
    assertEquals(1, dispatchMatchers.size());

    ElementMatcher<MethodDescription> nonSyntheticApply =
        named("apply")
            .and(takesArguments(1))
            .and(takesArgument(0, named("org.scalatest.events.Event")))
            .and(not(isSynthetic()))
            .and(not(isBridge()));

    for (String typeName : instrumentation.knownMatchingTypes()) {
      TypeDescription typeDescription = TypeDescription.ForLoadedType.of(Class.forName(typeName));
      List<MethodDescription> matched =
          findAdvisableMatches(typeDescription, ignoreMatcher, dispatchMatchers.get(0));
      assertEquals(1, matched.size(), typeName + " matched: " + matched);

      boolean hasNonSyntheticApply =
          !typeDescription.getDeclaredMethods().filter(nonSyntheticApply).isEmpty();
      String expectedMethod = hasNonSyntheticApply ? "apply" : "doApply";
      assertEquals(
          expectedMethod,
          matched.get(0).getName(),
          typeName
              + " should advise "
              + expectedMethod
              + " (hasNonSyntheticApply="
              + hasNonSyntheticApply
              + ")");
      assertFalse(
          matched.get(0).isSynchronized(),
          typeName
              + "."
              + expectedMethod
              + "(Event) must not be ACC_SYNCHRONIZED so enter advice runs outside the reporter"
              + " monitor");
    }
  }

  @Test
  void sortingReporterMatcherEvaluatesEachTypeIndependentlyWhenSameNameLoadedAcrossVersions() {
    ScalatestReporterModule module = new ScalatestReporterModule();
    ElementMatcher<? super MethodDescription> ignoreMatcher = module.methodIgnoreMatcher();

    SortingReporterInstrumentation instrumentation = new SortingReporterInstrumentation();
    List<ElementMatcher<? super MethodDescription>> dispatchMatchers = new ArrayList<>();
    instrumentation.methodAdvice((matcher, adviceName, additionalAdviceNames) -> {
      if (adviceName.endsWith("DispatchEventAdvice")) {
        dispatchMatchers.add(matcher);
      }
    });
    assertEquals(1, dispatchMatchers.size());
    ElementMatcher<? super MethodDescription> dispatchMatcher = dispatchMatchers.get(0);

    String reporterName = "org.scalatest.tools.TestSortingReporter";
    TypeDescription scala2Like =
        new ByteBuddy()
            .subclass(Object.class)
            .name(reporterName)
            .defineMethod("apply", void.class, Visibility.PUBLIC)
            .withParameters(Event.class)
            .intercept(StubMethod.INSTANCE)
            .defineMethod(
                "doApply", void.class, Visibility.PUBLIC, SynchronizationState.SYNCHRONIZED)
            .withParameters(Event.class)
            .intercept(StubMethod.INSTANCE)
            .make()
            .getTypeDescription();
    TypeDescription scala3Like =
        new ByteBuddy()
            .subclass(Object.class)
            .name(reporterName)
            .defineMethod(
                "apply",
                void.class,
                Visibility.PUBLIC,
                SyntheticState.SYNTHETIC,
                MethodManifestation.BRIDGE)
            .withParameters(Event.class)
            .intercept(StubMethod.INSTANCE)
            .defineMethod("doApply", void.class, Visibility.PUBLIC)
            .withParameters(Event.class)
            .intercept(StubMethod.INSTANCE)
            .make()
            .getTypeDescription();

    List<MethodDescription> scala2Matches =
        findAdvisableMatches(scala2Like, ignoreMatcher, dispatchMatcher);
    assertEquals(1, scala2Matches.size(), "Scala 2 matched: " + scala2Matches);
    assertEquals("apply", scala2Matches.get(0).getName());

    List<MethodDescription> scala3Matches =
        findAdvisableMatches(scala3Like, ignoreMatcher, dispatchMatcher);
    assertEquals(1, scala3Matches.size(), "Scala 3 matched: " + scala3Matches);
    assertEquals("doApply", scala3Matches.get(0).getName());

    List<MethodDescription> scala2MatchesAgain =
        findAdvisableMatches(scala2Like, ignoreMatcher, dispatchMatcher);
    assertEquals(1, scala2MatchesAgain.size(), "Scala 2 matched again: " + scala2MatchesAgain);
    assertEquals("apply", scala2MatchesAgain.get(0).getName());
  }

  private static List<MethodDescription> findAdvisableMatches(
      TypeDescription typeDescription,
      ElementMatcher<? super MethodDescription> ignoreMatcher,
      ElementMatcher<? super MethodDescription> adviceMatcher) {
    MethodGraph.Linked graph =
        MethodGraph.Compiler.ForDeclaredMethods.INSTANCE.compile((TypeDefinition) typeDescription);
    List<MethodDescription> matched = new ArrayList<>();
    for (MethodDescription.InDefinedShape method : typeDescription.getDeclaredMethods()) {
      boolean reachable =
          method.isPrivate()
              || method.isStatic()
              || method.isConstructor()
              || graph.locate(method.asSignatureToken()).getSort().isResolved();
      if (!ignoreMatcher.matches(method) && reachable && adviceMatcher.matches(method)) {
        matched.add(method);
      }
    }
    return matched;
  }

  private static List<String> targetTypeNames(Instrumenter instrumentation) {
    if (instrumentation instanceof Instrumenter.ForSingleType) {
      return singletonList(((Instrumenter.ForSingleType) instrumentation).instrumentedType());
    }
    if (instrumentation instanceof Instrumenter.ForKnownTypes) {
      return asList(((Instrumenter.ForKnownTypes) instrumentation).knownMatchingTypes());
    }
    throw new AssertionError("Unexpected Instrumenter type: " + instrumentation.getClass());
  }
}
