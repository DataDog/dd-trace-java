package datadog.trace.agent.tooling;

import datadog.trace.agent.tooling.bytebuddy.memoize.Memoizer;
import java.util.BitSet;
import javax.annotation.Nullable;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

/**
 * Skips hierarchy and context-store matchers that a type's memo rules out.
 *
 * <p>Each of those matchers is built from memoized matchers. For most, a type can match only if its
 * memo has one of a few memoized matcher ids set (see {@link Memoizer#necessaryMemoIds}). A
 * memoized matcher matches exactly when its id is in the type's memo, so a matcher whose ids are
 * all missing can't match the type, and skipping it changes no result. Matchers that can't be
 * analyzed always run.
 */
final class MemoDispatch {
  // for each matcher position, the memo ids one of which a matched type has; null if unknown
  private final int[][] idsByPosition;

  private MemoDispatch(int[][] idsByPosition) {
    this.idsByPosition = idsByPosition;
  }

  /** Dispatch for the given matchers; {@code null} if none of them can be skipped. */
  @Nullable
  static MemoDispatch of(MatchRecorder[] matchers) {
    int[][] idsByPosition = new int[matchers.length][];
    boolean any = false;
    for (int position = 0; position < matchers.length; position++) {
      ElementMatcher<TypeDescription> typeMatcher = matchers[position].typeMatcher();
      if (null != typeMatcher) {
        idsByPosition[position] = Memoizer.necessaryMemoIds(typeMatcher);
        any |= null != idsByPosition[position];
      }
    }
    return any ? new MemoDispatch(idsByPosition) : null;
  }

  /**
   * The memo to dispatch {@code target} with; {@code null} if it can't be determined, in which case
   * every matcher runs. The result is shared and must not be modified.
   */
  @Nullable
  static BitSet memoOf(TypeDescription target) {
    try {
      return Memoizer.memoOf(target);
    } catch (Throwable e) {
      return null;
    }
  }

  /** Whether the matcher at {@code position} can't match a type with this memo. */
  boolean rulesOut(int position, BitSet memo) {
    int[] ids = idsByPosition[position];
    if (null == ids) {
      return false;
    }
    for (int id : ids) {
      if (memo.get(id)) {
        return false;
      }
    }
    return true;
  }
}
