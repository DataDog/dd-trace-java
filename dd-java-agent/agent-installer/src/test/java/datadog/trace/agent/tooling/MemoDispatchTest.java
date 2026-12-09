package datadog.trace.agent.tooling;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.agent.tooling.bytebuddy.memoize.MemoizedMatchers;
import java.util.BitSet;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;
import net.bytebuddy.matcher.ElementMatchers;
import org.junit.jupiter.api.Test;

class MemoDispatchTest {

  private static final MemoizedMatchers MEMOIZED = new MemoizedMatchers();

  public static class Plain {}

  public static class Task implements Runnable {
    @Override
    public void run() {}
  }

  /** A hierarchy instrumentation matching the given type matcher. */
  static final class HierarchyMember implements Instrumenter.ForTypeHierarchy {
    private final ElementMatcher<TypeDescription> matcher;

    HierarchyMember(ElementMatcher<TypeDescription> matcher) {
      this.matcher = matcher;
    }

    @Override
    public String hierarchyMarkerType() {
      return null;
    }

    @Override
    public ElementMatcher<TypeDescription> hierarchyMatcher() {
      return matcher;
    }
  }

  @Test
  void skipsOnlyMatchersTheMemoRulesOut() {
    MatchRecorder[] matchers = {
      new MatchRecorder.ForHierarchy(
          0, new HierarchyMember(MEMOIZED.implementsInterface(named("java.lang.Runnable")))),
      // not analyzable: always runs
      new MatchRecorder.ForHierarchy(1, new HierarchyMember(ElementMatchers.isPublic())),
    };
    MemoDispatch dispatch = MemoDispatch.of(matchers);

    BitSet plain = MemoDispatch.memoOf(TypeDescription.ForLoadedType.of(Plain.class));
    assertTrue(dispatch.rulesOut(0, plain));
    assertFalse(dispatch.rulesOut(1, plain));

    BitSet task = MemoDispatch.memoOf(TypeDescription.ForLoadedType.of(Task.class));
    assertFalse(dispatch.rulesOut(0, task));
    assertFalse(dispatch.rulesOut(1, task));
  }

  @Test
  void noDispatchWhenNothingCanBeSkipped() {
    MatchRecorder[] matchers = {
      new MatchRecorder.ForHierarchy(0, new HierarchyMember(ElementMatchers.isPublic())),
    };
    assertNull(MemoDispatch.of(matchers));
  }
}
