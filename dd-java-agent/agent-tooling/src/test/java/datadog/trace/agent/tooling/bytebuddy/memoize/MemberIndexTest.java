package datadog.trace.agent.tooling.bytebuddy.memoize;

import static datadog.trace.agent.tooling.bytebuddy.matcher.MemberPattern.field;
import static datadog.trace.agent.tooling.bytebuddy.matcher.MemberPattern.method;
import static datadog.trace.agent.tooling.bytebuddy.matcher.MemberPattern.methodAnnotatedWith;
import static datadog.trace.agent.tooling.bytebuddy.matcher.MemberPattern.methodNamed;
import static net.bytebuddy.matcher.ElementMatchers.isStatic;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.agent.tooling.bytebuddy.SharedTypePools;
import datadog.trace.agent.tooling.bytebuddy.matcher.MemberPattern;
import datadog.trace.agent.tooling.bytebuddy.outline.OutlineMembers;
import datadog.trace.agent.tooling.bytebuddy.outline.TypePoolFacade;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import net.bytebuddy.description.ByteCodeElement;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class MemberIndexTest {

  private static final Class<?>[] CORPUS = {
    String.class,
    Thread.class,
    java.util.Arrays.class,
    java.util.HashMap.class,
    java.util.concurrent.CompletableFuture.class,
    java.util.concurrent.ForkJoinTask.class,
    java.util.Date.class
  };

  @BeforeAll
  static void registerTypePools() {
    SharedTypePools.registerIfAbsent(SharedTypePools.simpleCache());
  }

  @Test
  @SuppressWarnings("rawtypes")
  void routingRecordsTheSameMatchesAsEvaluatingEveryMatcher() {
    List<ElementMatcher> methodMatchers = new ArrayList<>();
    methodMatchers.add(method("subscribe"));
    methodMatchers.add(methodNamed("exec", "fork", "join", "invoke"));
    methodMatchers.add(method("then*"));
    methodMatchers.add(method("*Async"));
    methodMatchers.add(method("get", "()?"));
    methodMatchers.add(method("valueOf").notStatic());
    methodMatchers.add(methodAnnotatedWith("java.lang.Deprecated", "java.lang.SafeVarargs"));
    methodMatchers.add(method("*", "(Ljava/lang/String;*)V"));
    methodMatchers.add(named("toString").and(takesArguments(0))); // residual
    methodMatchers.add(isStatic()); // residual
    methodMatchers.add(method("get")); // shares exact names with earlier patterns
    methodMatchers.add(methodNamed("valueOf", "indexOf"));
    assertSameRecording(methodMatchers, true);

    List<ElementMatcher> fieldMatchers = new ArrayList<>();
    fieldMatchers.add(field("value"));
    fieldMatchers.add(field("hash", "I"));
    fieldMatchers.add(field("*"));
    fieldMatchers.add(named("count")); // residual
    fieldMatchers.add(field("hash")); // shares an exact name with an earlier pattern
    assertSameRecording(fieldMatchers, false);
  }

  /**
   * The same comparison over outline flyweights, which the memoizer actually visits: they keep only
   * annotations of interest and masked modifiers, unlike the loaded members above.
   */
  @Test
  @SuppressWarnings({"rawtypes", "unchecked"})
  void routingOverOutlineFlyweightsRecordsTheSameMatches() {
    List<ElementMatcher> matchers = new ArrayList<>();
    matchers.add(method("subscribe"));
    matchers.add(methodNamed("exec", "fork", "join", "invoke"));
    matchers.add(method("then*"));
    matchers.add(method("*Async"));
    matchers.add(method("get", "()?"));
    matchers.add(method("valueOf").notStatic());
    matchers.add(methodAnnotatedWith("java.lang.Deprecated", "java.lang.SafeVarargs"));
    matchers.add(method("*", "(Ljava/lang/String;*)V"));
    matchers.add(named("toString").and(takesArguments(0))); // residual
    matchers.add(isStatic()); // residual
    MemberIndex index = MemberIndex.EMPTY;
    for (int id = 0; id < matchers.size(); id++) {
      ElementMatcher matcher = matchers.get(id);
      index =
          matcher instanceof MemberPattern
              ? index.with((MemberPattern) matcher, id)
              : index.withResidual(id);
    }
    MemberIndex routing = index;

    boolean wasFull = TypePoolFacade.disableFullDescriptions();
    TypePoolFacade.switchContext(MemberIndexTest.class.getClassLoader());
    try {
      int visited = 0;
      for (Class<?> type : CORPUS) {
        TypeDescription outline = TypePoolFacade.INSTANCE.describe(type.getName()).resolve();
        int[] count = {0};
        // flyweights are only valid during the visit, so compare inside it
        OutlineMembers.visitMethods(
            outline,
            new BitSet(),
            (member, memo) -> {
              BitSet routed = new BitSet();
              routing.match((ByteCodeElement.Member) member, routed, matchers);
              BitSet everything = new BitSet();
              for (int id = 0; id < matchers.size(); id++) {
                if (matchers.get(id).matches(member)) {
                  everything.set(id);
                }
              }
              assertEquals(everything, routed, () -> "routing differs for " + member);
              count[0]++;
            });
        visited += count[0];
      }
      assertTrue(visited > 100, "the corpus should have plenty of methods: " + visited);
    } finally {
      if (wasFull) {
        TypePoolFacade.enableFullDescriptions();
      }
    }
  }

  /**
   * A field pattern registered as a method matcher, or the reverse, would never match and quietly
   * disable an instrumentation. It's our own bug, so it trips an assertion before anything is
   * registered.
   */
  @Test
  void aPatternRegisteredUnderTheWrongKindTripsAnAssertion() {
    assertThrows(
        AssertionError.class,
        () -> Memoizer.prepare(Memoizer.MatcherKind.METHOD, field("misregistered"), false));
    assertThrows(
        AssertionError.class,
        () -> Memoizer.prepare(Memoizer.MatcherKind.FIELD, method("misregistered"), false));
  }

  @SuppressWarnings({"rawtypes", "unchecked"})
  private static void assertSameRecording(List<ElementMatcher> matchers, boolean methods) {
    MemberIndex index = MemberIndex.EMPTY;
    for (int id = 0; id < matchers.size(); id++) {
      ElementMatcher matcher = matchers.get(id);
      index =
          matcher instanceof MemberPattern
              ? index.with((MemberPattern) matcher, id)
              : index.withResidual(id);
    }
    for (Class<?> type : CORPUS) {
      TypeDescription description = TypeDescription.ForLoadedType.of(type);
      List<? extends ByteCodeElement.Member> members =
          methods ? description.getDeclaredMethods() : description.getDeclaredFields();
      for (ByteCodeElement.Member member : members) {
        BitSet routed = new BitSet();
        index.match(member, routed, matchers);
        BitSet everything = new BitSet();
        for (int id = 0; id < matchers.size(); id++) {
          if (matchers.get(id).matches(member)) {
            everything.set(id);
          }
        }
        assertEquals(everything, routed, () -> "routing differs for " + member);
      }
    }
  }
}
