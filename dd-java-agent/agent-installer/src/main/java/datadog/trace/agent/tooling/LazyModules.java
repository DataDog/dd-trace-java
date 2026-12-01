package datadog.trace.agent.tooling;

import datadog.trace.agent.tooling.bytebuddy.memoize.Memoizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Tracks instrumentation modules whose loading is deferred until one of their known types is first
 * matched, and the matchers published to the {@link CombiningMatcher}.
 *
 * <p>Matching threads only read immutable snapshots: the set of transformation ids that still
 * belong to unloaded modules, the ids of modules that turned out to be unusable, and the current
 * matchers. Loading a module happens at most once, under the builder's lock, and then publishes new
 * snapshots; ids that aren't pending cost one snapshot read per matched type.
 */
final class LazyModules {
  private static final Logger log = LoggerFactory.getLogger(LazyModules.class);

  private final CombiningTransformerBuilder builder;

  // indexed by transformation id; only written before installation
  private InstrumenterIndex.LazyModule[] byTransformationId = new InstrumenterIndex.LazyModule[0];

  // prototype: lazy modules with hierarchy members, by the supertype names that trigger them;
  // only written before installation, then read by the memoizer's type observer
  private final Map<String, List<InstrumenterIndex.LazyModule>> hierarchyTriggers = new HashMap<>();
  private volatile boolean hierarchyPending;

  // immutable snapshots, replaced as modules are loaded
  private volatile BitSet pending = new BitSet();
  private volatile BitSet unusable = new BitSet();
  private volatile MatchRecorder[] matchers;

  LazyModules(CombiningTransformerBuilder builder) {
    this.builder = builder;
  }

  /**
   * Registers a lazy module before installation; not thread-safe. Returns {@code false} if it was
   * already registered, e.g. seen on a second pass over the index.
   */
  boolean register(InstrumenterIndex.LazyModule lazyModule) {
    if (lazyModule.transformationCount <= 0 || lazyModule.firstTransformationId < 0) {
      return false;
    }
    int end = lazyModule.firstTransformationId + lazyModule.transformationCount;
    if (byTransformationId.length < end) {
      byTransformationId = Arrays.copyOf(byTransformationId, end);
    }
    if (null != byTransformationId[lazyModule.firstTransformationId]) {
      return false;
    }
    BitSet nextPending = (BitSet) pending.clone();
    for (int id = lazyModule.firstTransformationId; id < end; id++) {
      byTransformationId[id] = lazyModule;
      nextPending.set(id);
    }
    pending = nextPending;
    if (null != lazyModule.hierarchyTriggers) {
      for (String trigger : lazyModule.hierarchyTriggers) {
        hierarchyTriggers.computeIfAbsent(trigger, unused -> new ArrayList<>()).add(lazyModule);
      }
    }
    return true;
  }

  /**
   * Prototype: starts loading hierarchy modules on demand, once all modules are registered. The
   * memoizer reports each type whose matches it's about to compute, supertypes first, and a type
   * named by a module's trigger loads that module before its matches are computed. A type that can
   * match the module has a trigger in its hierarchy, so it's always matched after the module loads.
   */
  void observeHierarchyTriggers() {
    if (!hierarchyTriggers.isEmpty()) {
      hierarchyPending = true;
      Memoizer.observeTypes(this::loadTriggered); // volatile write: publishes the trigger map
    }
  }

  /** Prototype diagnostics: whether {@code typeName} would still trigger loading a module. */
  boolean isPendingTrigger(String typeName) {
    List<InstrumenterIndex.LazyModule> triggered = hierarchyTriggers.get(typeName);
    if (null != triggered) {
      BitSet currentPending = pending;
      for (InstrumenterIndex.LazyModule lazyModule : triggered) {
        if (currentPending.get(lazyModule.firstTransformationId)) {
          return true;
        }
      }
    }
    return false;
  }

  /** Whether hierarchy modules may still be waiting for their triggers. */
  boolean hierarchyPending() {
    return hierarchyPending;
  }

  private void loadTriggered(String typeName) {
    List<InstrumenterIndex.LazyModule> triggered = hierarchyTriggers.get(typeName);
    if (null != triggered) {
      BitSet currentPending = pending;
      for (InstrumenterIndex.LazyModule lazyModule : triggered) {
        if (currentPending.get(lazyModule.firstTransformationId)) {
          load(lazyModule);
        }
      }
    }
  }

  /** Whether any modules were registered for lazy loading. */
  boolean isEmpty() {
    return byTransformationId.length == 0;
  }

  void publishMatchers(MatchRecorder[] matchers) {
    this.matchers = matchers;
  }

  /** The latest published matchers, or {@code null} if none were published. */
  MatchRecorder[] matchers() {
    return matchers;
  }

  /**
   * Loads any pending modules among the matched transformation ids, then removes ids of modules
   * that couldn't be used from the matches.
   */
  void loadMatched(BitSet ids) {
    BitSet currentPending = pending;
    if (currentPending.intersects(ids)) {
      for (int id = ids.nextSetBit(0); id >= 0; id = ids.nextSetBit(id + 1)) {
        if (currentPending.get(id)) {
          load(byTransformationId[id]);
        }
      }
    }
    BitSet currentUnusable = unusable;
    if (!currentUnusable.isEmpty()) {
      ids.andNot(currentUnusable);
    }
  }

  private void load(InstrumenterIndex.LazyModule lazyModule) {
    synchronized (builder) {
      if (!pending.get(lazyModule.firstTransformationId)) {
        return; // another thread loaded it first
      }
      boolean applied = builder.applyLazyInstrumentation(lazyModule);
      BitSet nextPending = (BitSet) pending.clone();
      BitSet nextUnusable = applied ? unusable : (BitSet) unusable.clone();
      int end = lazyModule.firstTransformationId + lazyModule.transformationCount;
      for (int id = lazyModule.firstTransformationId; id < end; id++) {
        nextPending.clear(id);
        if (!applied) {
          nextUnusable.set(id);
        }
      }
      unusable = nextUnusable;
      pending = nextPending; // published last: matchers and advice are in place by now
      if (log.isDebugEnabled()) {
        log.debug(
            "Lazily {} instrumentation module {}",
            applied ? "loaded" : "skipped",
            lazyModule.moduleName);
      }
    }
  }
}
