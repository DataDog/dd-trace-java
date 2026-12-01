package datadog.trace.agent.tooling;

import static datadog.trace.api.config.TraceInstrumentationConfig.EXPERIMENTAL_DEFER_INTEGRATIONS_UNTIL;
import static datadog.trace.util.AgentThreadFactory.AgentThread.RETRANSFORMER;

import datadog.trace.agent.tooling.bytebuddy.matcher.ClassFileSieve;
import datadog.trace.agent.tooling.bytebuddy.matcher.CustomExcludes;
import datadog.trace.agent.tooling.bytebuddy.matcher.ProxyClassIgnores;
import datadog.trace.agent.tooling.bytebuddy.memoize.Memoizer;
import datadog.trace.agent.tooling.bytebuddy.outline.TypePoolFacade;
import datadog.trace.api.InstrumenterConfig;
import datadog.trace.api.time.TimeUtils;
import datadog.trace.util.AgentTaskScheduler;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.utility.JavaModule;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Combines separate matcher results into a single bit-set for {@link SplittingTransformer}. */
final class CombiningMatcher implements AgentBuilder.RawMatcher {
  private static final Logger log = LoggerFactory.getLogger(CombiningMatcher.class);

  private static final boolean DEFER_MATCHING =
      null != InstrumenterConfig.get().deferIntegrationsUntil();

  private static final Set<String> DEFERRED_CLASSLOADER_NAMES =
      InstrumenterConfig.get().getDeferredClassLoaders();

  private static final boolean DEFER_ALL = DEFERRED_CLASSLOADER_NAMES.isEmpty();

  // optimization to avoid repeated allocations inside BitSet as matched ids are set
  static final int MAX_COMBINED_ID_HINT = 512;

  /** Matcher results shared between {@link CombiningMatcher} and {@link SplittingTransformer} */
  static final ThreadLocal<BitSet> recordedMatches =
      ThreadLocal.withInitial(() -> new BitSet(MAX_COMBINED_ID_HINT));

  private final KnownTypesIndex knownTypesIndex = KnownTypesIndex.readIndex();

  private final BitSet knownTypesMask;
  private final MatchRecorder[] matchers;

  // modules loaded on first match; null when lazy loading is off or nothing was deferred
  private final LazyModules lazyModules;

  private volatile boolean deferring;

  CombiningMatcher(
      Instrumentation instrumentation,
      BitSet knownTypesMask,
      List<MatchRecorder> matchers,
      LazyModules lazyModules) {
    this.knownTypesMask = knownTypesMask;
    this.matchers = matchers.toArray(new MatchRecorder[0]);
    this.lazyModules = null != lazyModules && !lazyModules.isEmpty() ? lazyModules : null;

    if (SIEVE_SUPERTYPES) {
      Memoizer.sieveSupertypes(this::provesSupertypeEmpty);
    }

    if (DEFER_MATCHING) {
      scheduleResumeMatching(instrumentation, InstrumenterConfig.get().deferIntegrationsUntil());
    }
  }

  @Override
  public boolean matches(
      TypeDescription target,
      ClassLoader classLoader,
      JavaModule module,
      Class<?> classBeingRedefined,
      ProtectionDomain pd) {

    // check initial requests to see if we should defer matching until retransformation
    if (DEFER_MATCHING && null == classBeingRedefined && deferring && isDeferred(classLoader)) {
      return false;
    }

    BitSet ids = recordedMatches.get();
    ids.clear();

    if (SieveDryRun.ENABLED) {
      SieveDryRun.before(target, lazyModules);
    }

    long fromTick = InstrumenterMetrics.tick();
    knownTypesIndex.apply(target.getName(), knownTypesMask, ids);
    boolean knownTypeMiss = ids.isEmpty();
    if (knownTypeMiss) {
      InstrumenterMetrics.knownTypeMiss(fromTick);
    } else {
      InstrumenterMetrics.knownTypeHit(fromTick);
    }

    if (SIEVE_SKIP && knownTypeMiss) {
      trySkip(target);
    }

    if (null != lazyModules && lazyModules.hierarchyPending()) {
      // walk the hierarchy first: a trigger met on the way loads its module, whose matchers then
      // run for this type (results are memoized, so the matchers below reuse them)
      Memoizer.observeHierarchy(target);
    }

    MatchRecorder[] current = currentMatchers(ids);
    BitSet skip = MEMO_DISPATCH ? skippable(current, target) : null;
    for (int i = 0; i < current.length; i++) {
      if (null != skip && skip.get(i)) {
        continue; // a hierarchy matcher this type's memo rules out
      }
      MatchRecorder matcher = current[i];
      try {
        matcher.record(target, classLoader, classBeingRedefined, ids);
      } catch (Throwable e) {
        if (log.isDebugEnabled()) {
          log.debug("Instrumentation matcher unexpected exception - {}", matcher.describe(), e);
        }
      }
    }

    InstrumenterMetrics.matchType(fromTick);

    if (SieveDryRun.ENABLED && ids.isEmpty()) {
      try {
        SieveDryRun.record(target, knownTypeMiss, lazyModules);
      } catch (Throwable ignored) {
        // diagnostics only
      }
    }

    return !ids.isEmpty();
  }

  /** Prototype switch: record provably empty memos from the class file, before matching. */
  private static final boolean SIEVE_SKIP = Boolean.getBoolean("dd.prototype.sieve.skip");

  private static final java.util.concurrent.atomic.AtomicLong sieveChecked =
      new java.util.concurrent.atomic.AtomicLong();
  private static final java.util.concurrent.atomic.AtomicLong sieveSkipped =
      new java.util.concurrent.atomic.AtomicLong();
  private static volatile String sieveUnlowered;

  /** Prototype switch: also prove supertypes' memos empty from their own class files. */
  private static final boolean SIEVE_SUPERTYPES =
      SIEVE_SKIP && !Boolean.getBoolean("dd.prototype.sieve.skip.leaves.only");

  private static final java.util.concurrent.atomic.AtomicLong supertypesProven =
      new java.util.concurrent.atomic.AtomicLong();

  private static final java.util.concurrent.atomic.AtomicLong sieveNanos =
      new java.util.concurrent.atomic.AtomicLong();

  static {
    if (SIEVE_SKIP) {
      Runtime.getRuntime()
          .addShutdownHook(
              new Thread(
                  () ->
                      System.err.println(
                          "\n=== sieve skip: checked "
                              + sieveChecked
                              + ", skipped "
                              + sieveSkipped
                              + ", supertypes proven "
                              + supertypesProven
                              + ", sieve time "
                              + sieveNanos.get() / 1000000
                              + " ms; outlines: transform targets "
                              + TypePoolFacade.outlineSplit()[0]
                              + " ("
                              + TypePoolFacade.outlineSplit()[1] / 1000000
                              + " ms), other types "
                              + TypePoolFacade.outlineSplit()[2]
                              + " ("
                              + TypePoolFacade.outlineSplit()[3] / 1000000
                              + " ms)"
                              + (null != sieveUnlowered
                                  ? ", disabled by unlowered " + sieveUnlowered
                                  : "")),
                  "sieve-skip-report"));
    }
  }

  /** The skip plan and its sieve, for one set of registered matchers. */
  private static final class SkipState {
    final Memoizer.SkipPlan plan;
    final ClassFileSieve sieve;

    SkipState(Memoizer.SkipPlan plan) {
      this.plan = plan;
      this.sieve =
          null == plan.unlowered
              ? new ClassFileSieve(plan.exact, plan.prefixes, plan.suffixes)
              : null;
    }
  }

  private volatile SkipState skipState;

  /**
   * Records an empty memo for {@code target} when its class file proves one: no memoized matcher
   * can match its own name or anything it declares (no needle is in its constant pool), and its
   * direct supertypes' memos pass nothing on. Memoized matchers then answer from the no-match
   * filter without parsing the type. Anything uncertain leaves the type to normal matching.
   */
  private void trySkip(TypeDescription target) {
    long start = System.nanoTime();
    try {
      doTrySkip(target);
    } finally {
      sieveNanos.addAndGet(System.nanoTime() - start);
    }
  }

  private void doTrySkip(TypeDescription target) {
    sieveChecked.incrementAndGet();
    byte[] bytes = TypePoolFacade.currentTargetBytecode();
    String name = target.getName();
    if (null == bytes || !name.equals(TypePoolFacade.currentTargetName())) {
      return;
    }
    SkipState state = currentSkipState();
    if (null == state.sieve || state.plan.nameMayMatch(name)) {
      return;
    }
    if (null != lazyModules && lazyModules.isPendingTrigger(name)) {
      return; // its memoization must load a module
    }
    if (provesEmpty(state, name, bytes, 0) && stillCurrent(state)) {
      Memoizer.recordNoMatch(name);
      sieveSkipped.incrementAndGet();
    }
  }

  private static final int MAX_SUPERTYPE_DEPTH = 8;

  /**
   * Whether the class file proves the named type's memo empty: no needle in its constant pool, and
   * each direct supertype's memo known to pass nothing on, or proven so from its own class file.
   */
  private boolean provesEmpty(SkipState state, String name, byte[] bytes, int depth) {
    List<String> supertypes = state.sieve.clearSupertypes(bytes);
    if (null == supertypes) {
      return false; // a needle is present, or the bytes couldn't be walked
    }
    for (String supertype : supertypes) {
      if (null != lazyModules && lazyModules.isPendingTrigger(supertype)) {
        return false; // its memoization must load a module
      }
      int memoState = Memoizer.superMemoState(supertype);
      if (memoState == 0) {
        continue;
      }
      if (memoState == 1 || !SIEVE_SUPERTYPES || depth >= MAX_SUPERTYPE_DEPTH) {
        return false;
      }
      // not seen yet: try its own class file
      if (!proveSupertypeEmpty(state, supertype, depth + 1)) {
        return false;
      }
    }
    return true;
  }

  private boolean proveSupertypeEmpty(SkipState state, String supertype, int depth) {
    if (state.plan.nameMayMatch(supertype)) {
      return false;
    }
    byte[] superBytes = TypePoolFacade.unparsedBytecode(supertype);
    if (null == superBytes
        || !provesEmpty(state, supertype, superBytes, depth)
        || !stillCurrent(state)) {
      return false;
    }
    Memoizer.recordNoMatch(supertype);
    supertypesProven.incrementAndGet();
    return true;
  }

  /** The supertype sieve the memoizer consults before memoizing a supertype it hasn't seen. */
  private boolean provesSupertypeEmpty(String name, byte[] bytes) {
    SkipState state = currentSkipState();
    if (null == state.sieve || state.plan.nameMayMatch(name)) {
      return false;
    }
    if (null != lazyModules && lazyModules.isPendingTrigger(name)) {
      return false;
    }
    if (provesEmpty(state, name, bytes, 1) && stillCurrent(state)) {
      supertypesProven.incrementAndGet();
      return true;
    }
    return false;
  }

  /** The skip plan for the matchers registered now; rebuilt when modules add matchers. */
  private SkipState currentSkipState() {
    SkipState state = skipState;
    if (null == state || state.plan.matcherCount != Memoizer.matcherCount()) {
      skipState = state = new SkipState(Memoizer.skipPlan());
      sieveUnlowered = state.plan.unlowered;
    }
    return state;
  }

  /**
   * Whether no matchers were added while proving with {@code state}: a lazily loaded module adds
   * its matchers before it stops being a pending trigger, so a proof that raced a load either saw
   * the trigger pending or is discarded here.
   */
  private static boolean stillCurrent(SkipState state) {
    return state.plan.matcherCount == Memoizer.matcherCount();
  }

  /** Prototype switch: dispatch hierarchy matchers through the type's memo. */
  private static final boolean MEMO_DISPATCH = Boolean.getBoolean("dd.prototype.memo.dispatch");

  private static final ThreadLocal<BitSet> SKIP = ThreadLocal.withInitial(BitSet::new);

  /** Hierarchy matchers indexed by the memo ids they need, for one array of matchers. */
  private static final class Dispatch {
    final MatchRecorder[] matchers;
    final BitSet prunable = new BitSet(); // positions of hierarchy matchers with known memo ids
    int[][] positionsByMemoId = new int[0][];

    Dispatch(MatchRecorder[] matchers) {
      this.matchers = matchers;
      for (int i = 0; i < matchers.length; i++) {
        int[] memoIds = null;
        if (matchers[i] instanceof MatchRecorder.ForHierarchy) {
          memoIds = ((MatchRecorder.ForHierarchy) matchers[i]).necessaryMemoIds;
        } else if (matchers[i] instanceof MatchRecorder.ForContextStore) {
          memoIds = ((MatchRecorder.ForContextStore) matchers[i]).necessaryMemoIds;
        }
        {
          if (null != memoIds && memoIds.length > 0) {
            prunable.set(i);
            for (int memoId : memoIds) {
              add(memoId, i);
            }
          }
        }
      }
    }

    private void add(int memoId, int position) {
      if (memoId >= positionsByMemoId.length) {
        positionsByMemoId = java.util.Arrays.copyOf(positionsByMemoId, memoId + 1);
      }
      int[] positions = positionsByMemoId[memoId];
      if (null == positions) {
        positionsByMemoId[memoId] = new int[] {position};
      } else {
        positions = java.util.Arrays.copyOf(positions, positions.length + 1);
        positions[positions.length - 1] = position;
        positionsByMemoId[memoId] = positions;
      }
    }
  }

  private volatile Dispatch dispatch;

  /**
   * The positions of hierarchy matchers that can't match {@code target}: each needs one of a set of
   * memo ids, and the target's memo has none of them. A memoized matcher matches exactly when its
   * id is in that memo, so skipping these changes no result. {@code null} if nothing is skipped.
   */
  private BitSet skippable(MatchRecorder[] current, TypeDescription target) {
    Dispatch d = dispatch;
    if (null == d || d.matchers != current) {
      dispatch = d = new Dispatch(current);
    }
    if (SieveDryRun.ENABLED) {
      int always = 0;
      for (MatchRecorder m : current) {
        if (m instanceof MatchRecorder.ForHierarchy && !d.prunable.isEmpty()) {
          int[] memoIds = ((MatchRecorder.ForHierarchy) m).necessaryMemoIds;
          if (null == memoIds || memoIds.length == 0) {
            always++;
          }
        }
      }
      SieveDryRun.alwaysDispatched(always);
    }
    if (d.prunable.isEmpty()) {
      return null;
    }
    BitSet memo;
    try {
      memo = Memoizer.memoOf(target);
    } catch (Throwable e) {
      return null; // unknown: run every matcher
    }
    BitSet skip = SKIP.get();
    skip.clear();
    skip.or(d.prunable);
    int[][] positionsByMemoId = d.positionsByMemoId;
    for (int memoId = memo.nextSetBit(0);
        memoId >= 0 && memoId < positionsByMemoId.length;
        memoId = memo.nextSetBit(memoId + 1)) {
      int[] positions = positionsByMemoId[memoId];
      if (null != positions) {
        for (int position : positions) {
          skip.clear(position);
        }
      }
    }
    return skip;
  }

  /**
   * Loads any lazy modules among the known-type matches, then returns the matchers to run. Must be
   * called after the known-types index has recorded its matches.
   */
  private MatchRecorder[] currentMatchers(BitSet ids) {
    if (null == lazyModules) {
      return matchers;
    }
    lazyModules.loadMatched(ids);
    MatchRecorder[] published = lazyModules.matchers();
    return null != published ? published : matchers;
  }

  /** Arranges for any deferred matching to resume at the requested trigger point. */
  private void scheduleResumeMatching(Instrumentation instrumentation, String untilTrigger) {
    if (null != untilTrigger && !untilTrigger.isEmpty()) {
      long delay = TimeUtils.parseSimpleDelay(untilTrigger);
      if (delay < 0) {
        log.info(
            "Unrecognized value for dd.{}: {}",
            EXPERIMENTAL_DEFER_INTEGRATIONS_UNTIL,
            untilTrigger);
      } else if (delay >= 5) { // don't bother deferring small delays

        new AgentTaskScheduler(RETRANSFORMER)
            .schedule(this::resumeMatching, instrumentation, delay, TimeUnit.SECONDS);

        deferring = true;
      }
    }
  }

  /**
   * Scans loaded classes to find which ones we should retransform to resume matching them.
   *
   * <p>We try to only trigger retransformations for classes we know would match. Caching and
   * memoization means running matching twice is cheaper than unnecessary retransformations.
   */
  void resumeMatching(Instrumentation instrumentation) {
    if (!deferring) {
      return;
    }

    deferring = false;

    Iterator<Iterable<Class<?>>> rediscovery =
        AgentStrategies.rediscoveryStrategy().resolve(instrumentation).iterator();

    List<Class<?>> resuming = new ArrayList<>();
    while (rediscovery.hasNext()) {
      for (Class<?> clazz : rediscovery.next()) {
        ClassLoader classLoader = clazz.getClassLoader();
        if (isDeferred(classLoader)
            && !wouldIgnore(clazz.getName())
            && instrumentation.isModifiableClass(clazz)
            && wouldMatch(classLoader, clazz)) {
          resuming.add(clazz);
        }
      }
    }

    try {
      log.debug("Resuming deferred matching for {}", resuming);
      instrumentation.retransformClasses(resuming.toArray(new Class[0]));
    } catch (Throwable e) {
      log.debug("Problem resuming deferred matching", e);
    }
  }

  /**
   * Tests whether matches involving this class-loader should be deferred until later.
   *
   * <p>The bootstrap class-loader is never deferred.
   */
  private static boolean isDeferred(ClassLoader classLoader) {
    return null != classLoader
        && (DEFER_ALL || DEFERRED_CLASSLOADER_NAMES.contains(classLoader.getClass().getName()));
  }

  /** Tests whether this class would be ignored on retransformation. */
  private static boolean wouldIgnore(String name) {
    return name.indexOf('/') >= 0 // don't retransform lambdas
        || CustomExcludes.isExcluded(name)
        || ProxyClassIgnores.isIgnored(name);
  }

  /** Tests whether this class would be matched at least once on retransformation. */
  private boolean wouldMatch(ClassLoader classLoader, Class<?> clazz) {
    BitSet ids = recordedMatches.get();
    ids.clear();

    knownTypesIndex.apply(clazz.getName(), knownTypesMask, ids);
    MatchRecorder[] currentMatchers = currentMatchers(ids);
    if (!ids.isEmpty()) {
      return true;
    }

    TypeDescription target = new TypeDescription.ForLoadedType(clazz);

    for (MatchRecorder matcher : currentMatchers) {
      try {
        matcher.record(target, classLoader, clazz, ids);
        if (!ids.isEmpty()) {
          return true;
        }
      } catch (Throwable ignore) {
        // skip misbehaving matchers
      }
    }

    return false;
  }
}
