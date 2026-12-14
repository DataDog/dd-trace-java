package datadog.trace.agent.tooling.bytebuddy.memoize;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.Serializable;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;
import net.bytebuddy.matcher.ElementMatchers;
import org.junit.jupiter.api.Test;

class MemoizerDispatchTest {

  private static final MemoizedMatchers MEMOIZED = new MemoizedMatchers();

  public static class Plain {}

  public static class Task implements Runnable {
    @Override
    public void run() {}
  }

  public static class SerializableTask extends Task implements Serializable {}

  private static final Memoizer.MemoizingMatcher RUNNABLE =
      Memoizer.prepare(Memoizer.MatcherKind.INTERFACE, named("java.lang.Runnable"), true);

  private static final Memoizer.MemoizingMatcher SERIALIZABLE =
      Memoizer.prepare(Memoizer.MatcherKind.INTERFACE, named("java.io.Serializable"), true);

  @Test
  void aMemoizedMatcherNeedsItsOwnId() {
    assertArrayEquals(new int[] {RUNNABLE.matcherId}, Memoizer.necessaryMemoIds(RUNNABLE));
  }

  @Test
  void anyConjunctsIdsAreEnough() {
    // implementsInterface is isClass (internal, so ignored) and the interface matcher
    assertArrayEquals(
        new int[] {RUNNABLE.matcherId},
        Memoizer.necessaryMemoIds(MEMOIZED.implementsInterface(named("java.lang.Runnable"))));
    // an unknown part of a conjunction doesn't matter: the memoized part must still match
    assertArrayEquals(
        new int[] {RUNNABLE.matcherId},
        Memoizer.necessaryMemoIds(RUNNABLE.and(ElementMatchers.isPublic())));
  }

  @Test
  void everyDisjunctNeedsIds() {
    int[] ids = Memoizer.necessaryMemoIds(RUNNABLE.or(SERIALIZABLE));
    assertNotNull(ids);
    Arrays.sort(ids);
    int[] expected = {RUNNABLE.matcherId, SERIALIZABLE.matcherId};
    Arrays.sort(expected);
    assertArrayEquals(expected, ids);
    // an unknown alternative may match anything
    assertNull(Memoizer.necessaryMemoIds(RUNNABLE.or(ElementMatchers.isPublic())));
  }

  @Test
  void internalAndUnknownMatchersNeedNothing() {
    assertNull(Memoizer.necessaryMemoIds(Memoizer.isClass));
    assertNull(Memoizer.necessaryMemoIds(ElementMatchers.isPublic()));
  }

  @Test
  void aContextStoreMatcherNeedsItsStoreMatcher() {
    ElementMatcher<TypeDescription> contextField =
        MEMOIZED.declaresContextField("java.lang.Runnable", "java.lang.Object");
    // the store matcher is hasSuperType(named(key)), which memoizes one type matcher
    int[] ids = Memoizer.necessaryMemoIds(contextField);
    assertNotNull(ids);
    assertArrayEquals(
        Memoizer.necessaryMemoIds(MEMOIZED.hasSuperType(named("java.lang.Runnable"))), ids);
  }

  /**
   * The property dispatch relies on: when none of a matcher's necessary ids are in a type's memo,
   * the matcher doesn't match that type.
   */
  @Test
  void aTypeWithoutTheNecessaryIdsDoesNotMatch() {
    List<ElementMatcher<TypeDescription>> matchers =
        Arrays.asList(
            MEMOIZED.implementsInterface(named("java.lang.Runnable")),
            MEMOIZED.implementsInterface(named("java.io.Serializable")),
            MEMOIZED
                .implementsInterface(named("java.lang.Runnable"))
                .and(MEMOIZED.implementsInterface(named("java.io.Serializable"))),
            RUNNABLE.or(SERIALIZABLE),
            MEMOIZED.declaresContextField("java.lang.Runnable", "java.lang.Object"));
    for (Class<?> type : new Class<?>[] {Plain.class, Task.class, SerializableTask.class}) {
      TypeDescription description = TypeDescription.ForLoadedType.of(type);
      BitSet memo = Memoizer.memoOf(description);
      for (ElementMatcher<TypeDescription> matcher : matchers) {
        int[] ids = Memoizer.necessaryMemoIds(matcher);
        assertNotNull(ids, matcher.toString());
        boolean allowed = false;
        for (int id : ids) {
          allowed |= memo.get(id);
        }
        if (!allowed) {
          assertFalse(matcher.matches(description), type + " " + matcher);
        }
      }
    }
    // and the memos do tell the types apart
    assertFalse(
        Memoizer.memoOf(TypeDescription.ForLoadedType.of(Plain.class)).get(RUNNABLE.matcherId));
    assertTrue(
        Memoizer.memoOf(TypeDescription.ForLoadedType.of(Task.class)).get(RUNNABLE.matcherId));
  }
}
