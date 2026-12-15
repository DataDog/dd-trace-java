package datadog.trace.agent.tooling.bytebuddy.memoize;

import static net.bytebuddy.matcher.ElementMatchers.not;

import datadog.instrument.utils.ClassNameFilter;
import datadog.trace.agent.tooling.InstrumenterMetrics;
import datadog.trace.agent.tooling.bytebuddy.TypeInfoCache;
import datadog.trace.agent.tooling.bytebuddy.TypeInfoCache.SharedTypeInfo;
import datadog.trace.agent.tooling.bytebuddy.matcher.MemberPattern;
import datadog.trace.agent.tooling.bytebuddy.outline.OutlineMembers;
import datadog.trace.agent.tooling.bytebuddy.outline.TypePoolFacade;
import datadog.trace.agent.tooling.bytebuddy.outline.WithLocation;
import datadog.trace.api.InstrumenterConfig;
import datadog.trace.api.cache.DDCache;
import datadog.trace.api.cache.DDCaches;
import de.thetaphi.forbiddenapis.SuppressForbidden;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.annotation.Nullable;
import net.bytebuddy.description.annotation.AnnotationDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;
import net.bytebuddy.matcher.ElementMatchers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@SuppressForbidden
@SuppressWarnings("rawtypes")
public final class Memoizer {
  private static final Logger log = LoggerFactory.getLogger(Memoizer.class);

  enum MatcherKind {
    ANNOTATION,
    FIELD,
    METHOD,
    CLASS,
    INTERFACE,
    TYPE // i.e. class or interface
  }

  private static final BitSet NO_MATCH = new BitSet(0);

  // member matchers routed by what their names require; rebuilt as matchers are registered
  private static volatile MemberIndex fieldIndex = MemberIndex.EMPTY;
  private static volatile MemberIndex methodIndex = MemberIndex.EMPTY;

  private static final OutlineMembers.Visitor MATCH_FIELD = Memoizer::matchField;
  private static final OutlineMembers.Visitor MATCH_METHOD = Memoizer::matchMethod;

  private static void matchField(Object field, BitSet memo) {
    fieldIndex.match(field, memo, matchers);
  }

  private static void matchMethod(Object method, BitSet memo) {
    methodIndex.match(method, memo, matchers);
  }

  private static final int SIZE_HINT = 320; // estimated number of matchers

  // records the kind of matcher and whether matches should be inherited
  private static final BitSet annotationMatcherIds = new BitSet(SIZE_HINT);
  private static final BitSet classMatcherIds = new BitSet(SIZE_HINT);
  private static final BitSet interfaceMatcherIds = new BitSet(SIZE_HINT);
  private static final BitSet inheritedMatcherIds = new BitSet(SIZE_HINT);

  // matchers that are ready for memoization
  static final List<ElementMatcher> matchers = new ArrayList<>();

  // small cache to de-duplicate memoization requests
  private static final DDCache<ElementMatcher, MemoizingMatcher> memoizingMatcherCache =
      DDCaches.newFixedSizeIdentityCache(8);

  private static final boolean namesAreUnique = InstrumenterConfig.get().isResolverNamesAreUnique();

  // compact filter recording uninteresting types
  private static final ClassNameFilter noMatchFilter = NoMatchFilter.build();

  // caches positive memoized matches
  private static final TypeInfoCache<BitSet> memos =
      new TypeInfoCache<>(InstrumenterConfig.get().getResolverMemoPoolSize(), namesAreUnique);

  // local memoized results, used to detect circular references
  static final ThreadLocal<Map<String, BitSet>> localMemosHolder =
      ThreadLocal.withInitial(HashMap::new);

  private static final int INTERNAL_MATCHERS = 3; // isClass, isConcrete, isPartial

  // memoize whether the type is a class
  static final MemoizingMatcher isClass = prepare(MatcherKind.CLASS, ElementMatchers.any(), true);

  // memoize whether the type is a concrete class, i.e. no abstract methods
  static final MemoizingMatcher isConcrete =
      prepare(MatcherKind.CLASS, not(ElementMatchers.isAbstract()), false);

  // memoize whether this is based on partial information due to missing types
  static final MemoizingMatcher isPartial = prepare(MatcherKind.TYPE, ElementMatchers.none(), true);

  public static void resetState() {
    // no need to reset the state if we haven't added any external matchers
    if (matchers.size() > INTERNAL_MATCHERS) {
      noMatchFilter.clear();
      Memoizer.clear();
    }
  }

  public static void clear() {
    memos.clear();
  }

  static MemoizingMatcher withMatcherId(ElementMatcher matcher) {
    return new MemoizingMatcher(matchers.size());
  }

  /** Prepares a matcher for memoization. */
  static <T> MemoizingMatcher prepare(
      MatcherKind kind, ElementMatcher<T> matcher, boolean inherited) {
    // our own pattern registered under the wrong kind would never match; a test catches it,
    // before anything is registered
    assert !(matcher instanceof MemberPattern)
            || ((MemberPattern) matcher).isForMethods() == (kind == MatcherKind.METHOD)
        : "Member pattern registered as a " + kind + " matcher: " + matcher;

    MemoizingMatcher memoizingMatcher =
        memoizingMatcherCache.computeIfAbsent(matcher, Memoizer::withMatcherId);

    int matcherId = memoizingMatcher.matcherId;
    if (matcherId < matchers.size()) {
      return memoizingMatcher; // de-duplicated matcher
    } else {
      matchers.add(matcher);
    }

    switch (kind) {
      case ANNOTATION:
        annotationMatcherIds.set(matcherId);
        break;
      case FIELD:
        fieldIndex =
            matcher instanceof MemberPattern
                ? fieldIndex.with((MemberPattern) matcher, matcherId)
                : fieldIndex.withResidual(matcherId);
        break;
      case METHOD:
        methodIndex =
            matcher instanceof MemberPattern
                ? methodIndex.with((MemberPattern) matcher, matcherId)
                : methodIndex.withResidual(matcherId);
        break;
      case CLASS:
        classMatcherIds.set(matcherId);
        break;
      case INTERFACE:
        interfaceMatcherIds.set(matcherId);
        break;
      case TYPE:
        classMatcherIds.set(matcherId);
        interfaceMatcherIds.set(matcherId);
        break;
    }

    if (inherited) {
      inheritedMatcherIds.set(matcherId);
    }

    return memoizingMatcher;
  }

  /** Matcher wrapper that triggers memoization on request. */
  static final class MemoizingMatcher
      extends ElementMatcher.Junction.ForNonNullValues<TypeDescription> {
    final int matcherId;

    MemoizingMatcher(int matcherId) {
      this.matcherId = matcherId;
    }

    @Override
    protected boolean doMatch(TypeDescription target) {
      return memoOf(target).get(matcherId);
    }
  }

  /**
   * The memo that memoized matchers consult for {@code type}: a memoized matcher matches the type
   * exactly when its id is set here. Computes it if it isn't known yet. The result is shared, so it
   * must not be modified.
   */
  public static BitSet memoOf(TypeDescription type) {
    String name = type.getName();
    if (noMatchFilter.contains(name) || "java.lang.Object".equals(name) || type.isPrimitive()) {
      return NO_MATCH;
    }
    return doMemoize(type, localMemosHolder.get());
  }

  /**
   * Ids of memoized matchers, at least one of which is set in the memo of any type {@code matcher}
   * matches; {@code null} if that isn't known. Understands memoized matchers, context-store
   * matchers, and ByteBuddy {@code and}/{@code or} combinations of them. Ids set for nearly every
   * type ({@code isClass}, {@code isConcrete}, {@code isPartial}) don't count.
   */
  @Nullable
  public static int[] necessaryMemoIds(ElementMatcher<?> matcher) {
    BitSet ids = necessaryIds(matcher, 0);
    return null != ids && !ids.isEmpty() ? ids.stream().toArray() : null;
  }

  @Nullable
  private static BitSet necessaryIds(ElementMatcher<?> matcher, int depth) {
    if (depth > 16) {
      return null;
    }
    if (matcher instanceof HasContextField) {
      // a context-store matcher first requires its store matcher
      return necessaryIds(((HasContextField) matcher).storeMatcher(), depth + 1);
    }
    if (matcher instanceof MemoizingMatcher) {
      int matcherId = ((MemoizingMatcher) matcher).matcherId;
      if (matcherId < INTERNAL_MATCHERS) {
        return null;
      }
      BitSet ids = new BitSet();
      ids.set(matcherId);
      return ids;
    }
    List<ElementMatcher<?>> parts;
    if (matcher instanceof ElementMatcher.Junction.Conjunction) {
      parts = junctionParts(JunctionParts.CONJUNCTION, matcher);
      if (null == parts) {
        return null;
      }
      // every part must match, so any one part's requirement is enough: take the smallest
      BitSet best = null;
      for (ElementMatcher<?> part : parts) {
        BitSet ids = necessaryIds(part, depth + 1);
        if (null != ids && (null == best || ids.cardinality() < best.cardinality())) {
          best = ids;
        }
      }
      return best;
    }
    if (matcher instanceof ElementMatcher.Junction.Disjunction) {
      parts = junctionParts(JunctionParts.DISJUNCTION, matcher);
      if (null == parts) {
        return null;
      }
      // any part may match, so each part needs a requirement
      BitSet union = new BitSet();
      for (ElementMatcher<?> part : parts) {
        BitSet ids = necessaryIds(part, depth + 1);
        if (null == ids) {
          return null;
        }
        union.or(ids);
      }
      return union;
    }
    return null;
  }

  /**
   * ByteBuddy keeps a junction's parts in a private field. Looked up on first use, so the agent
   * only pays for the reflection when memo dispatch is enabled; null if the field changes.
   */
  private static final class JunctionParts {
    static final java.lang.reflect.Field CONJUNCTION =
        junctionField(ElementMatcher.Junction.Conjunction.class);
    static final java.lang.reflect.Field DISJUNCTION =
        junctionField(ElementMatcher.Junction.Disjunction.class);

    @Nullable
    private static java.lang.reflect.Field junctionField(Class<?> junctionType) {
      try {
        java.lang.reflect.Field field = junctionType.getDeclaredField("matchers");
        field.setAccessible(true);
        return field;
      } catch (Throwable e) {
        return null;
      }
    }
  }

  @Nullable
  @SuppressWarnings("unchecked")
  private static List<ElementMatcher<?>> junctionParts(
      @Nullable java.lang.reflect.Field field, ElementMatcher<?> junction) {
    if (null == field || junction.getClass() != field.getDeclaringClass()) {
      return null; // a subclass may match differently
    }
    try {
      return (List<ElementMatcher<?>>) field.get(junction);
    } catch (Throwable e) {
      return null;
    }
  }

  static BitSet memoizeHierarchy(TypeDescription type, Map<String, BitSet> localMemos) {
    if (noMatchFilter.contains(type.getName())) {
      return NO_MATCH;
    } else {
      return doMemoize(type, localMemos);
    }
  }

  static BitSet doMemoize(TypeDescription type, Map<String, BitSet> localMemos) {

    String name = type.getName();
    BitSet memo = localMemos.get(name);
    if (null != memo) {
      return memo; // short-circuit circular references
    }

    long fromTick = InstrumenterMetrics.tick();
    SharedTypeInfo<BitSet> sharedMemo = memos.find(name);
    if (null != sharedMemo) {
      if (namesAreUnique || name.startsWith("java.") || sameOrigin(type, sharedMemo)) {
        InstrumenterMetrics.reuseTypeMemo(fromTick);
        return sharedMemo.get();
      }
    }

    localMemos.put(name, memo = new BitSet(matchers.size()));
    boolean wasFullParsing = TypePoolFacade.disableFullDescriptions(); // only need outlines here
    try {
      TypeDescription.Generic superType = type.getSuperClass();
      long superTick = InstrumenterMetrics.tick();
      if (null != superType && !"java.lang.Object".equals(superType.getTypeName())) {
        inherit(memoizeHierarchy(superType.asErasure(), localMemos), memo);
      }
      for (TypeDescription.Generic intf : type.getInterfaces()) {
        inherit(memoizeHierarchy(intf.asErasure(), localMemos), memo);
      }
      fromTick += (InstrumenterMetrics.tick() - superTick); // adjust to exclude super-type ticks
      for (AnnotationDescription ann : type.getDeclaredAnnotations()) {
        record(annotationMatcherIds, ann.getAnnotationType(), memo);
      }
      // members are visited with flyweight outlines where possible; nearly all of them match
      // nothing
      OutlineMembers.visitFields(type, memo, MATCH_FIELD);
      OutlineMembers.visitMethods(type, memo, MATCH_METHOD);
      record(type.isInterface() ? interfaceMatcherIds : classMatcherIds, type, memo);
    } catch (Throwable e) {
      // we're missing some type information so record the result as partial
      memo.set(isPartial.matcherId);
      if (log.isDebugEnabled()) {
        log.debug(
            "{} recording matches for type {}: {}",
            e.getClass().getSimpleName(),
            name,
            e.getMessage());
      }
    } finally {
      localMemos.remove(name);
      if (wasFullParsing) {
        TypePoolFacade.enableFullDescriptions();
      }
    }

    InstrumenterMetrics.buildTypeMemo(fromTick);

    // update no-match filter if there's no interesting matches and result is complete
    if (memo.nextSetBit(INTERNAL_MATCHERS) < 0 && !memo.get(isPartial.matcherId)) {
      noMatchFilter.add(name);
      return NO_MATCH;
    }

    // otherwise share result for this location (other locations may have different results)
    if (namesAreUnique || name.startsWith("java.") || !(type instanceof WithLocation)) {
      memos.share(name, 0, null, memo);
    } else {
      WithLocation origin = (WithLocation) type;
      memos.share(name, origin.getClassLoaderId(), origin.getClassFile(), memo);
    }

    return memo;
  }

  /** Any type not recorded as a definite "no-match" is a potential match. */
  static boolean potentialMatch(String name) {
    return !noMatchFilter.contains(name);
  }

  private static boolean sameOrigin(TypeDescription type, SharedTypeInfo<BitSet> sharedMemo) {
    return !(type instanceof WithLocation)
        || sharedMemo.sameClassLoader(((WithLocation) type).getClassLoaderId())
        || sharedMemo.sameClassFile(((WithLocation) type).getClassFile());
  }

  /** Inherit positive matches from a super-class or interface. */
  private static void inherit(BitSet superMemo, BitSet memo) {
    int matcherId = superMemo.nextSetBit(0);
    while (matcherId >= 0) {
      if (inheritedMatcherIds.get(matcherId)) {
        memo.set(matcherId);
      }
      matcherId = superMemo.nextSetBit(matcherId + 1);
    }
  }

  /** Run a series of memoized matchers and record positive matches. */
  @SuppressWarnings("unchecked")
  private static void record(BitSet matcherIds, Object type, BitSet memo) {
    int matcherId = matcherIds.nextSetBit(0);
    while (matcherId >= 0) {
      // can skip match if we've already inherited a positive result
      if (!memo.get(matcherId) && matchers.get(matcherId).matches(type)) {
        memo.set(matcherId);
      }
      matcherId = matcherIds.nextSetBit(matcherId + 1);
    }
  }
}
