package datadog.trace.instrumentation.scalatest;

import static java.util.Arrays.asList;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertFalse;

import datadog.trace.agent.tooling.Instrumenter;
import java.util.ArrayList;
import java.util.List;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDefinition;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.dynamic.scaffold.MethodGraph;
import net.bytebuddy.matcher.ElementMatcher;
import org.junit.jupiter.api.Test;

class ScalatestInstrumentationTest {

  @Test
  void advisedMethodsArePresentInDeclaredMethodGraphAndNotIgnored() throws ClassNotFoundException {
    ScalatestInstrumentation module = new ScalatestInstrumentation();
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
        Class<?> loadedType = Class.forName(typeName);
        TypeDescription typeDescription = TypeDescription.ForLoadedType.of(loadedType);
        MethodGraph.Linked graph =
            MethodGraph.Compiler.ForDeclaredMethods.INSTANCE.compile(
                (TypeDefinition) typeDescription);

        for (ElementMatcher<? super MethodDescription> adviceMatcher : adviceMatchers) {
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
          assertFalse(
              matched.isEmpty(),
              typeName
                  + " must have at least one non-ignored advisable method matching "
                  + adviceMatcher);
        }
      }
    }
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
