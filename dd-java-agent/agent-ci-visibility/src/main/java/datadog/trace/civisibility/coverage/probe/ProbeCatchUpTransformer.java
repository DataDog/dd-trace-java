package datadog.trace.civisibility.coverage.probe;

import datadog.trace.api.civisibility.coverage.ProbeCatchUp;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Inserts line probes into the classes that loaded while the tracer injected helper classes, which
 * got none when they loaded. The injection runs inside the tracer's transform of another class, and
 * the JDK runs no transformer of the tracer for a class that loads meanwhile on that thread. Those
 * classes are the supertypes of the helpers that no class loaded before, such as the netty handler
 * adapters that the tracer's netty helpers extend.
 *
 * <p>The supertypes of each injection's helpers are queued when the helpers are defined, and the
 * next method entry that looks up its probe array outside the recorder's fast path retransforms
 * them (see {@link ProbeCatchUp}). Registered as a retransforming transformer after the tracer's
 * own, this transformer acts on queued classes only, and leaves a class that has probes as it is,
 * so a queued class that got probes when it loaded is retransformed once for nothing. A queued
 * class that one of the tracer's integrations matches gets that integration's instrumentation in
 * the retransform too, which it missed in the same way. A class whose initializer ran before its
 * retransform keeps no probes in the initializer.
 *
 * <p>A retransform that runs inside a transformer, as code that a transformer runs can make it,
 * reaches no transformer of the tracer either, and so would undo the tracer's instrumentation of
 * the classes it retransforms. So the queued classes are retransformed only once a retransform of
 * {@link Canary} on the same thread reached this transformer. Until then they stay queued, and each
 * try waits a little longer than the one before.
 */
public final class ProbeCatchUpTransformer implements ClassFileTransformer, ProbeCatchUp.Classes {

  private static final Logger log = LoggerFactory.getLogger(ProbeCatchUpTransformer.class);

  private static final String RECORDER = "datadog/trace/api/civisibility/coverage/ProbeRecorder";

  /** The wait after the first retransform that ran inside a transformer, and the longest wait. */
  static final long FIRST_WAIT_NANOS = TimeUnit.MILLISECONDS.toNanos(1);

  static final long LONGEST_WAIT_NANOS = TimeUnit.SECONDS.toNanos(1);

  private final Instrumentation instrumentation;
  private final ProbeClassTransformer probes;

  /** The classes waiting for their retransform. */
  private final Set<Class<?>> queued = ConcurrentHashMap.newKeySet();

  /** The classes looked at for the queue: each class is looked at once. */
  private final Set<Class<?>> examined =
      Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

  /** Held by the thread that retransforms queued classes. */
  private final AtomicBoolean retransforming = new AtomicBoolean();

  /** The thread that retransforms {@link Canary}, while it does. */
  @Nullable private volatile Thread canaryThread;

  /** Whether the last retransform of {@link Canary} reached this transformer on its thread. */
  private volatile boolean canaryReached;

  /**
   * The wait after the last try that ran inside a transformer. Guarded by {@link #retransforming}.
   */
  private long waitNanos;

  /** Whether the next retransform waits until {@link #retryAtNanos}. */
  private volatile boolean waiting;

  private volatile long retryAtNanos;

  ProbeCatchUpTransformer(Instrumentation instrumentation, ProbeClassTransformer probes) {
    this.instrumentation = instrumentation;
    this.probes = probes;
  }

  /**
   * Registers a transformer after those registered so far, and has helper injections queue their
   * classes for it, if the JVM can retransform classes.
   */
  public static void install(Instrumentation instrumentation, ProbeClassTransformer probes) {
    if (!instrumentation.isRetransformClassesSupported()) {
      log.debug("The JVM cannot retransform classes, so the supertypes of helpers get no probes");
      return;
    }
    ProbeCatchUpTransformer transformer = new ProbeCatchUpTransformer(instrumentation, probes);
    instrumentation.addTransformer(transformer, true);
    ProbeCatchUp.start(transformer);
  }

  @Override
  public void helpersInjected(Collection<Class<?>> helpers) {
    try {
      Deque<Class<?>> toExamine = new ArrayDeque<>();
      for (Class<?> helper : helpers) {
        addSupertypes(helper, toExamine);
      }
      boolean added = false;
      for (Class<?> type = toExamine.poll(); type != null; type = toExamine.poll()) {
        ClassLoader loader = type.getClassLoader();
        // the supertypes of the boot loader's classes are its classes too
        if (loader == null || !examined.add(type)) {
          continue;
        }
        if (probes.accepts(loader, internalName(type)) && instrumentation.isModifiableClass(type)) {
          queued.add(type);
          added = true;
          PatcherStats.count("catch-up: classes queued");
        }
        addSupertypes(type, toExamine);
      }
      if (added) {
        ProbeCatchUp.setPending(true);
      }
    } catch (Throwable e) {
      log.debug("Could not queue the supertypes of injected helpers", e);
    }
  }

  private static void addSupertypes(Class<?> type, Deque<Class<?>> toExamine) {
    Class<?> superclass = type.getSuperclass();
    if (superclass != null) {
      toExamine.add(superclass);
    }
    Collections.addAll(toExamine, type.getInterfaces());
  }

  private static String internalName(Class<?> type) {
    return type.getName().replace('.', '/');
  }

  @Override
  public void insertProbes() {
    if (waiting && System.nanoTime() - retryAtNanos < 0) {
      return;
    }
    if (!retransforming.compareAndSet(false, true)) {
      return; // another thread retransforms the queued classes
    }
    try {
      Class<?>[] classes = queued.toArray(new Class<?>[0]);
      if (classes.length > 0) {
        retransformQueued(classes);
      }
      ProbeCatchUp.setPending(false);
      // classes that helpers queued meanwhile
      if (!queued.isEmpty()) {
        ProbeCatchUp.setPending(true);
      }
    } finally {
      retransforming.set(false);
    }
  }

  private void retransformQueued(Class<?>[] classes) {
    if (!retransformReachesThisTransformer()) {
      waitLonger();
      return;
    }
    waitNanos = 0;
    waiting = false;
    PatcherStats.count("catch-up: retransforms");
    if (retransform(classes) == null) {
      queued.removeAll(Arrays.asList(classes));
      return;
    }
    // a retransform changes all its classes or none: find the ones that fail
    for (Class<?> type : classes) {
      Throwable failure = retransform(type);
      queued.remove(type);
      if (failure != null) {
        ProbeLosses.classLost(
            internalName(type),
            "retransforming it to insert probes failed with " + failure,
            failure);
      }
    }
  }

  /**
   * Whether a retransform on this thread reaches the tracer's transformers, which it does not while
   * one of them runs on the thread.
   */
  private boolean retransformReachesThisTransformer() {
    canaryReached = false;
    canaryThread = Thread.currentThread();
    Throwable failure;
    try {
      failure = retransform(Canary.class);
    } finally {
      canaryThread = null;
    }
    if (failure != null) {
      log.debug("Could not retransform a class of the tracer", failure);
    }
    return failure == null && canaryReached;
  }

  /** Retransforms classes, and returns what the retransform threw, or {@code null}. */
  @Nullable
  private Throwable retransform(Class<?>... classes) {
    try {
      instrumentation.retransformClasses(classes);
      return null;
    } catch (Throwable e) {
      return e;
    }
  }

  /** After a try that ran inside a transformer. */
  private void waitLonger() {
    PatcherStats.count("catch-up: tries inside a transformer");
    waitNanos = waitNanos == 0 ? FIRST_WAIT_NANOS : Math.min(2 * waitNanos, LONGEST_WAIT_NANOS);
    retryAtNanos = System.nanoTime() + waitNanos;
    waiting = true;
  }

  @Override
  @Nullable
  public byte[] transform(
      ClassLoader loader,
      String className,
      Class<?> classBeingRedefined,
      ProtectionDomain protectionDomain,
      byte[] source) {
    if (classBeingRedefined == null) {
      return null;
    }
    if (classBeingRedefined == Canary.class) {
      if (Thread.currentThread() == canaryThread) {
        canaryReached = true;
      }
      return null;
    }
    if (!queued.contains(classBeingRedefined)) {
      return null;
    }
    if (hasProbes(source)) {
      PatcherStats.count("catch-up: classes that had probes");
      return null;
    }
    return probes.insertProbes(loader, className, source);
  }

  /** Whether a class file calls the recorder, as one with probes does. */
  static boolean hasProbes(byte[] source) {
    try {
      return new ClassFile(source).referencesClass(RECORDER);
    } catch (RuntimeException e) {
      return false; // inserting probes reports what is wrong with the class file
    }
  }

  /**
   * Retransformed to find out whether a retransform on the current thread reaches this transformer.
   * The tracer's transformers leave the tracer's own classes as they are, so its retransforms
   * change nothing.
   */
  static final class Canary {
    private Canary() {}
  }
}
