package datadog.trace.civisibility.coverage.probe;

import datadog.trace.api.civisibility.coverage.InstrumentedClass;
import datadog.trace.api.civisibility.coverage.ProbeCatchUp;
import datadog.trace.api.civisibility.coverage.ProbeRecorder;
import datadog.trace.util.stacktrace.StackWalkerFactory;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.io.InputStream;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.annotation.Nullable;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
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
 * next method entry that hands out a probe array retransforms them (see {@link ProbeCatchUp}). Each
 * retransform makes the JVM discard the JIT compilations in progress, so the queued classes that it
 * would give no probes are dropped first: those that got probes when they loaded, and interfaces
 * whose class file has no code. Registered as a retransforming transformer after the tracer's own,
 * this transformer acts on queued classes only, and leaves a class that has probes as it is. A
 * queued class that one of the tracer's integrations matches gets that integration's
 * instrumentation in the retransform too, which it missed in the same way. A class whose
 * initializer ran before its retransform keeps no probes in the initializer.
 *
 * <p>A retransform that runs inside a transformer, as code that a transformer runs can make it,
 * reaches no transformer of the tracer either, and so would undo the tracer's instrumentation of
 * the classes it retransforms. The JDK calls transformers from {@value #TRANSFORM_CLASS}.{@value
 * #TRANSFORM_METHOD}, so the queued classes are retransformed only by a thread with no such call on
 * its stack. Until then they stay queued, and each try waits a little longer than the one before.
 * If the first call of this transformer does not find that call on its own stack, no class is
 * queued.
 */
public final class ProbeCatchUpTransformer implements ClassFileTransformer, ProbeCatchUp.Classes {

  private static final Logger log = LoggerFactory.getLogger(ProbeCatchUpTransformer.class);

  private static final String RECORDER = "datadog/trace/api/civisibility/coverage/ProbeRecorder";

  /** The class and method that the JDK calls transformers from. */
  static final String TRANSFORM_CLASS = "sun.instrument.InstrumentationImpl";

  static final String TRANSFORM_METHOD = "transform";

  /** The wait after the first try that ran inside a transformer, and the longest wait. */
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

  /**
   * Whether a thread's stack shows the JDK's call of transformers, as found by the first call of
   * {@link #transform}; {@code null} before it.
   */
  @Nullable private volatile Boolean stackShowsTransforms;

  /**
   * The wait after the last try that ran inside a transformer. Guarded by {@link #retransforming}.
   */
  @SuppressFBWarnings(
      value = "AT_NONATOMIC_64BIT_PRIMITIVE",
      justification = "Only the thread that set retransforming reads or writes it")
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
    if (Boolean.FALSE.equals(stackShowsTransforms)) {
      return;
    }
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
    Boolean stackShowsTransforms = this.stackShowsTransforms;
    if (stackShowsTransforms == null) {
      return; // known at the next class load
    }
    if (!stackShowsTransforms) {
      queued.clear();
      ProbeCatchUp.setPending(false);
      return;
    }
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
      // classes that stayed queued, or that helpers queued meanwhile
      if (!queued.isEmpty()) {
        ProbeCatchUp.setPending(true);
      }
    } finally {
      retransforming.set(false);
    }
  }

  private void retransformQueued(Class<?>[] classes) {
    if (insideTransformer()) {
      waitLonger();
      return;
    }
    waitNanos = 0;
    waiting = false;
    Set<Class<?>> withProbes = classesWithProbes(classes);
    List<Class<?>> toRetransform = new ArrayList<>(classes.length);
    for (Class<?> type : classes) {
      if (withProbes.contains(type)) {
        queued.remove(type);
        PatcherStats.count("catch-up: classes that had probes");
      } else if (type.isInterface() && !hasCode(type)) {
        queued.remove(type);
        PatcherStats.count("catch-up: interfaces without code");
      } else {
        toRetransform.add(type);
      }
    }
    if (toRetransform.isEmpty()) {
      return;
    }
    PatcherStats.count("catch-up: retransforms");
    if (retransform(toRetransform.toArray(new Class<?>[0])) == null) {
      queued.removeAll(toRetransform);
      return;
    }
    // a retransform changes all its classes or none: find the ones that fail
    for (Class<?> type : toRetransform) {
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
   * The given classes that got probes when they loaded, found in one pass over the classes
   * registered with the recorder. A class that shares its name with another of the given classes
   * may be missed, and is then retransformed for nothing.
   */
  private static Set<Class<?>> classesWithProbes(Class<?>[] classes) {
    Map<String, Class<?>> byName = new HashMap<>();
    for (Class<?> type : classes) {
      byName.put(internalName(type), type);
    }
    Set<Class<?>> withProbes = new HashSet<>();
    int classCount = ProbeRecorder.getClassCount();
    for (int classId = 0; classId < classCount; classId++) {
      InstrumentedClass instrumentedClass = ProbeRecorder.getInstrumentedClass(classId);
      if (instrumentedClass != null) {
        Class<?> type = byName.get(instrumentedClass.name());
        if (type != null && type.getClassLoader() == instrumentedClass.loader()) {
          withProbes.add(type);
        }
      }
    }
    return withProbes;
  }

  /** Whether a transformer runs on this thread, as the JDK's call of transformers shows. */
  static boolean insideTransformer() {
    return StackWalkerFactory.INSTANCE.walk(
        frames -> frames.anyMatch(ProbeCatchUpTransformer::callsTransformers));
  }

  private static boolean callsTransformers(StackTraceElement frame) {
    return TRANSFORM_METHOD.equals(frame.getMethodName())
        && TRANSFORM_CLASS.equals(frame.getClassName());
  }

  /**
   * Whether a method of a class has code, as read from the class file that its loader finds. A
   * class file that cannot be read counts as having code.
   */
  static boolean hasCode(Class<?> type) {
    try (InputStream classFile = type.getResourceAsStream("/" + internalName(type) + ".class")) {
      if (classFile == null) {
        return true;
      }
      CodeFinder codeFinder = new CodeFinder();
      new ClassReader(classFile)
          .accept(
              codeFinder, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
      return codeFinder.found;
    } catch (Throwable e) {
      return true;
    }
  }

  /** Finds a method with code: one that is neither abstract nor native. */
  private static final class CodeFinder extends ClassVisitor {
    boolean found;

    CodeFinder() {
      super(Opcodes.ASM9);
    }

    @Override
    @Nullable
    public MethodVisitor visitMethod(
        int access, String name, String descriptor, String signature, String[] exceptions) {
      if ((access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) == 0) {
        found = true;
      }
      return null;
    }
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
    if (stackShowsTransforms == null) {
      findWhetherStackShowsTransforms();
    }
    if (classBeingRedefined == null || !queued.contains(classBeingRedefined)) {
      return null;
    }
    if (hasProbes(source)) {
      PatcherStats.count("catch-up: retransformed classes that had probes");
      return null;
    }
    return probes.insertProbes(loader, className, source);
  }

  /** Called inside a transform, so the JDK's call of transformers is on the stack if it shows. */
  private void findWhetherStackShowsTransforms() {
    boolean shows = insideTransformer();
    if (!shows) {
      log.debug(
          "The stack does not show the JDK's call of transformers, so the supertypes of helpers"
              + " get no probes");
    }
    stackShowsTransforms = shows;
  }

  /** Whether a class file calls the recorder, as one with probes does. */
  static boolean hasProbes(byte[] source) {
    try {
      return new ClassFile(source).referencesClass(RECORDER);
    } catch (RuntimeException e) {
      return false; // inserting probes reports what is wrong with the class file
    }
  }
}
