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
import java.util.function.Consumer;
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

  private static void matchField(BitSet matcherIds, Object field, BitSet memo) {
    fieldIndex.match(field, memo, matchers);
  }

  private static void matchMethod(BitSet matcherIds, Object method, BitSet memo) {
    methodIndex.match(method, memo, matchers);
  }

  private static final int SIZE_HINT = 320; // estimated number of matchers

  // records the kind of matcher and whether matches should be inherited (written under lock)
  private static final BitSet annotationMatcherIds = new BitSet(SIZE_HINT);
  private static final BitSet fieldMatcherIds = new BitSet(SIZE_HINT);
  private static final BitSet methodMatcherIds = new BitSet(SIZE_HINT);
  private static final BitSet classMatcherIds = new BitSet(SIZE_HINT);
  private static final BitSet interfaceMatcherIds = new BitSet(SIZE_HINT);
  private static final BitSet inheritedMatcherIds = new BitSet(SIZE_HINT);

  // matchers that are ready for memoization (written under lock)
  static final List<ElementMatcher> matchers = new ArrayList<>();

  // immutable copy of the above that memoization reads, replaced whenever a matcher is added,
  // so matchers added after installation (by lazily loaded modules) are published safely
  private static volatile Snapshot snapshot = new Snapshot();

  // told each type name as its matches are computed, if set (used to load modules lazily)
  private static volatile Consumer<String> typeObserver;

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

  /**
   * Tells {@code observer} the name of each type whose matches are about to be computed, before any
   * of them are: its supertypes' names come first, as the hierarchy is walked. Types whose matches
   * are already known aren't reported again.
   */
  public static void observeTypes(Consumer<String> observer) {
    typeObserver = observer;
  }

  /** Computes and records the matches of {@code type} and its supertypes, if not known already. */
  public static void observeHierarchy(TypeDescription type) {
    if (!noMatchFilter.contains(type.getName())) {
      doMemoize(type, localMemosHolder.get());
    }
  }

  /**
   * The memo that memoized matchers consult for {@code type}: a memoized matcher matches the type
   * exactly when its id is set here.
   */
  public static BitSet memoOf(TypeDescription type) {
    String name = type.getName();
    if (noMatchFilter.contains(name) || "java.lang.Object".equals(name) || type.isPrimitive()) {
      return NO_MATCH;
    }
    return doMemoize(type, localMemosHolder.get());
  }

  /**
   * Memo ids at least one of which is set in the memo of any type {@code matcher} matches; {@code
   * null} if that isn't known. Understands memoized matchers and ByteBuddy {@code and}/{@code or}
   * combinations of them; the internal ids (set for nearly every class) don't count.
   */
  @SuppressWarnings("unchecked")
  public static int[] necessaryMemoIds(ElementMatcher<?> matcher) {
    BitSet ids = necessaryIds(matcher);
    return null != ids ? ids.stream().toArray() : null;
  }

  private static BitSet necessaryIds(ElementMatcher<?> matcher) {
    if (matcher instanceof MemoizingMatcher) {
      int matcherId = ((MemoizingMatcher) matcher).matcherId;
      if (matcherId < INTERNAL_MATCHERS) {
        return null;
      }
      BitSet ids = new BitSet();
      ids.set(matcherId);
      return ids;
    } else if (matcher instanceof ElementMatcher.Junction.Conjunction) {
      BitSet best = null; // any one conjunct's requirement is enough: take the smallest
      for (ElementMatcher<?> child : junctionParts(matcher)) {
        BitSet ids = necessaryIds(child);
        if (null != ids && (null == best || ids.cardinality() < best.cardinality())) {
          best = ids;
        }
      }
      return best;
    } else if (matcher instanceof ElementMatcher.Junction.Disjunction) {
      BitSet union = new BitSet(); // every alternative needs a requirement
      for (ElementMatcher<?> child : junctionParts(matcher)) {
        BitSet ids = necessaryIds(child);
        if (null == ids) {
          return null;
        }
        union.or(ids);
      }
      return union;
    }
    return null;
  }

  @SuppressWarnings("unchecked")
  private static List<ElementMatcher<?>> junctionParts(ElementMatcher<?> junction) {
    try {
      java.lang.reflect.Field field = junction.getClass().getDeclaredField("matchers");
      field.setAccessible(true);
      return (List<ElementMatcher<?>>) field.get(junction);
    } catch (ReflectiveOperationException | RuntimeException e) {
      return java.util.Collections.singletonList(ElementMatchers.any()); // unknown
    }
  }

  /** Immutable view of the matchers and their kinds. */
  private static final class Snapshot {
    final ElementMatcher[] matchers;
    final BitSet annotationIds;
    final BitSet fieldIds;
    final BitSet methodIds;
    final BitSet classIds;
    final BitSet interfaceIds;
    final BitSet inheritedIds;

    Snapshot() {
      this.matchers = Memoizer.matchers.toArray(new ElementMatcher[0]);
      this.annotationIds = (BitSet) annotationMatcherIds.clone();
      this.fieldIds = (BitSet) fieldMatcherIds.clone();
      this.methodIds = (BitSet) methodMatcherIds.clone();
      this.classIds = (BitSet) classMatcherIds.clone();
      this.interfaceIds = (BitSet) interfaceMatcherIds.clone();
      this.inheritedIds = (BitSet) inheritedMatcherIds.clone();
    }
  }

  /** Prepares a matcher for memoization. */
  static <T> MemoizingMatcher prepare(
      MatcherKind kind, ElementMatcher<T> matcher, boolean inherited) {
    synchronized (matchers) {
      MemoizingMatcher memoizingMatcher = doPrepare(kind, matcher, inherited);
      snapshot = new Snapshot();
      return memoizingMatcher;
    }
  }

  private static <T> MemoizingMatcher doPrepare(
      MatcherKind kind, ElementMatcher<T> matcher, boolean inherited) {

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
        fieldMatcherIds.set(matcherId);
        fieldIndex =
            matcher instanceof MemberPattern
                ? fieldIndex.with((MemberPattern) matcher, matcherId)
                : fieldIndex.withResidual(matcherId);
        break;
      case METHOD:
        methodMatcherIds.set(matcherId);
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
      String targetName = target.getName();
      if (noMatchFilter.contains(targetName)
          || "java.lang.Object".equals(targetName)
          || target.isPrimitive()) {
        return false;
      } else {
        return doMemoize(target, localMemosHolder.get()).get(matcherId);
      }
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

    Consumer<String> observer = typeObserver;
    if (null != observer) {
      observer.accept(name); // may add matchers, which this type and its subtypes then see
    }

    localMemos.put(name, memo = new BitSet(snapshot.matchers.length));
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
      // read after walking the supertypes, which may have loaded modules with new matchers
      Snapshot current = snapshot;
      for (AnnotationDescription ann : type.getDeclaredAnnotations()) {
        record(current, current.annotationIds, ann.getAnnotationType(), memo);
      }
      // members are visited with flyweight outlines where possible; nearly all of them match
      // nothing
      OutlineMembers.visitFields(type, current.fieldIds, memo, MATCH_FIELD);
      OutlineMembers.visitMethods(type, current.methodIds, memo, MATCH_METHOD);
      record(current, type.isInterface() ? current.interfaceIds : current.classIds, type, memo);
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
    BitSet inheritedIds = snapshot.inheritedIds;
    int matcherId = superMemo.nextSetBit(0);
    while (matcherId >= 0) {
      if (inheritedIds.get(matcherId)) {
        memo.set(matcherId);
      }
      matcherId = superMemo.nextSetBit(matcherId + 1);
    }
  }

  /** Run a series of memoized matchers and record positive matches. */
  @SuppressWarnings("unchecked")
  private static void record(Snapshot current, BitSet matcherIds, Object type, BitSet memo) {
    int matcherId = matcherIds.nextSetBit(0);
    while (matcherId >= 0) {
      // can skip match if we've already inherited a positive result
      if (!memo.get(matcherId) && current.matchers[matcherId].matches(type)) {
        memo.set(matcherId);
      }
      matcherId = matcherIds.nextSetBit(matcherId + 1);
    }
  }
}
