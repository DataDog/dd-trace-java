package datadog.trace.agent.tooling.bytebuddy.memoize;

import datadog.trace.agent.tooling.bytebuddy.matcher.MemberPattern;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.bytebuddy.description.ByteCodeElement;
import net.bytebuddy.matcher.ElementMatcher;

/**
 * Routes each member to the member matchers that could possibly match it.
 *
 * <p>{@link MemberPattern}s are indexed by what their name requires: exact names by name, prefixes
 * and suffixes in short lists, and patterns without a name constraint by whether they need declared
 * annotations. Other matchers are residual and see every member. Routing only selects candidates;
 * each selected matcher still decides, so results are the same as evaluating every matcher.
 *
 * <p>Instances are immutable; registering a matcher returns a new index.
 */
final class MemberIndex {
  static final MemberIndex EMPTY =
      new MemberIndex(
          new HashMap<>(), 0, new Entry[0], new Entry[0], new Entry[0], new Entry[0], new int[0]);

  private static final int LONG_NAME_BUCKET = 63;

  /** A pattern with its matcher id. */
  static final class Entry {
    final String anchor;
    final int matcherId;
    final MemberPattern pattern;

    Entry(String anchor, int matcherId, MemberPattern pattern) {
      this.anchor = anchor;
      this.matcherId = matcherId;
      this.pattern = pattern;
    }
  }

  private final Map<String, Entry[]> exact;
  private final long exactLengthMask;
  private final Entry[] prefixes;
  private final Entry[] suffixes;
  private final Entry[] annotated; // no name constraint, needs annotations
  private final Entry[] unconstrained; // no name constraint, no annotation requirement
  private final int[] residual; // matchers that aren't member patterns

  private MemberIndex(
      Map<String, Entry[]> exact,
      long exactLengthMask,
      Entry[] prefixes,
      Entry[] suffixes,
      Entry[] annotated,
      Entry[] unconstrained,
      int[] residual) {
    this.exact = exact;
    this.exactLengthMask = exactLengthMask;
    this.prefixes = prefixes;
    this.suffixes = suffixes;
    this.annotated = annotated;
    this.unconstrained = unconstrained;
    this.residual = residual;
  }

  MemberIndex with(MemberPattern pattern, int matcherId) {
    String[] names = pattern.exactNames();
    if (null != names) {
      Map<String, Entry[]> newExact = new HashMap<>(exact);
      long mask = exactLengthMask;
      for (String name : names) {
        newExact.put(name, append(newExact.get(name), new Entry(name, matcherId, pattern)));
        mask |= 1L << Math.min(name.length(), LONG_NAME_BUCKET);
      }
      return new MemberIndex(
          newExact, mask, prefixes, suffixes, annotated, unconstrained, residual);
    }
    if (null != pattern.namePrefix()) {
      return new MemberIndex(
          exact,
          exactLengthMask,
          append(prefixes, new Entry(pattern.namePrefix(), matcherId, pattern)),
          suffixes,
          annotated,
          unconstrained,
          residual);
    }
    if (null != pattern.nameSuffix()) {
      return new MemberIndex(
          exact,
          exactLengthMask,
          prefixes,
          append(suffixes, new Entry(pattern.nameSuffix(), matcherId, pattern)),
          annotated,
          unconstrained,
          residual);
    }
    if (pattern.requiresAnnotations()) {
      return new MemberIndex(
          exact,
          exactLengthMask,
          prefixes,
          suffixes,
          append(annotated, new Entry(null, matcherId, pattern)),
          unconstrained,
          residual);
    }
    return new MemberIndex(
        exact,
        exactLengthMask,
        prefixes,
        suffixes,
        annotated,
        append(unconstrained, new Entry(null, matcherId, pattern)),
        residual);
  }

  MemberIndex withResidual(int matcherId) {
    int[] newResidual = Arrays.copyOf(residual, residual.length + 1);
    newResidual[residual.length] = matcherId;
    return new MemberIndex(
        exact, exactLengthMask, prefixes, suffixes, annotated, unconstrained, newResidual);
  }

  /** Records which member matchers match the given member. */
  void match(Object member, BitSet memo, List<ElementMatcher> matchers) {
    ByteCodeElement.Member element = (ByteCodeElement.Member) member;
    String name = element.getInternalName();
    if ((exactLengthMask & (1L << Math.min(name.length(), LONG_NAME_BUCKET))) != 0) {
      Entry[] entries = exact.get(name);
      if (null != entries) {
        evaluate(entries, element, memo);
      }
    }
    for (Entry entry : prefixes) {
      if (name.startsWith(entry.anchor)) {
        evaluate(entry, element, memo);
      }
    }
    for (Entry entry : suffixes) {
      if (name.endsWith(entry.anchor)) {
        evaluate(entry, element, memo);
      }
    }
    if (annotated.length > 0 && !element.getDeclaredAnnotations().isEmpty()) {
      evaluate(annotated, element, memo);
    }
    if (unconstrained.length > 0) {
      evaluate(unconstrained, element, memo);
    }
    for (int matcherId : residual) {
      if (!memo.get(matcherId) && matchers.get(matcherId).matches(member)) {
        memo.set(matcherId);
      }
    }
  }

  private static void evaluate(Entry[] entries, ByteCodeElement.Member element, BitSet memo) {
    for (Entry entry : entries) {
      evaluate(entry, element, memo);
    }
  }

  private static void evaluate(Entry entry, ByteCodeElement.Member element, BitSet memo) {
    // can skip match if we've already recorded (or inherited) a positive result
    if (!memo.get(entry.matcherId) && entry.pattern.matches(element)) {
      memo.set(entry.matcherId);
    }
  }

  private static Entry[] append(Entry[] entries, Entry entry) {
    if (null == entries) {
      return new Entry[] {entry};
    }
    Entry[] copy = Arrays.copyOf(entries, entries.length + 1);
    copy[entries.length] = entry;
    return copy;
  }
}
