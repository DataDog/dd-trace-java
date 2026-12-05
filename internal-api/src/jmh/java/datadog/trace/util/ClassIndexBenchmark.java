package datadog.trace.util;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.Stack;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.Vector;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OperationsPerInvocation;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

/**
 * Exact-class membership for a small set of JDK classes: the shape of stream fusion's check that a
 * pipeline's source is a trusted collection, {@code TRUSTED.contains(collection.getClass())}.
 *
 * <p>Compares {@code HashSet<Class<?>>} (what that check uses today), {@link ClassIndex}, a linear
 * {@code ==} scan of a {@code Class[]}, {@link WeakClassIndex}, and {@code identityHash*}: the same
 * open-addressed table as {@link ClassIndex} but keyed by {@link System#identityHashCode}, to
 * compare hashing by name with hashing by identity. Each uses the same 10 trusted classes. {@code
 * *Hits} looks up those 10 classes; {@code *Misses} looks up 10 other collection classes. Scores
 * are per lookup ({@link OperationsPerInvocation}).
 *
 * <p>Run on JDK 8 and a recent JDK: plain {@code java -jar} runs JMH's forks on the JDK running the
 * jar, so pass {@code -jvm} to choose another.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Fork(3)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@State(Scope.Benchmark)
public class ClassIndexBenchmark {
  private static final int LOOKUPS = 10;

  private Class<?>[] trusted;
  private Class<?>[] hits;
  private Class<?>[] misses;

  private Set<Class<?>> hashSet;
  private ClassIndex classIndex;
  private WeakClassIndex weakClassIndex;
  private int[] identityHashes;
  private Class<?>[] identityClasses;

  @Setup
  public void setUp() {
    trusted =
        new Class<?>[] {
          ArrayList.class,
          LinkedList.class,
          HashSet.class,
          LinkedHashSet.class,
          Arrays.asList(1).getClass(),
          new HashMap<>().keySet().getClass(),
          new HashMap<>().values().getClass(),
          new HashMap<>().entrySet().getClass(),
          new LinkedHashMap<>().keySet().getClass(),
          new LinkedHashMap<>().values().getClass()
        };
    // the same classes in another order, so a hit isn't always the first probe or array element
    hits = new Class<?>[LOOKUPS];
    for (int i = 0; i < LOOKUPS; i++) {
      hits[i] = trusted[(i * 7) % LOOKUPS];
    }
    misses =
        new Class<?>[] {
          TreeSet.class,
          ArrayDeque.class,
          Vector.class,
          Stack.class,
          PriorityQueue.class,
          CopyOnWriteArrayList.class,
          ConcurrentLinkedQueue.class,
          LinkedBlockingQueue.class,
          ConcurrentSkipListSet.class,
          new TreeMap<>().keySet().getClass()
        };

    hashSet = new HashSet<>(Arrays.asList(trusted));
    classIndex = ClassIndex.of(trusted);
    weakClassIndex = new WeakClassIndex(trusted.length);
    for (Class<?> type : trusted) {
      weakClassIndex.add(type);
    }
    int size = StringIndex.EmbeddingSupport.capacityFor(trusted.length);
    identityHashes = new int[size];
    identityClasses = new Class<?>[size];
    for (Class<?> type : trusted) {
      int h = identityHash(type);
      int i = h & (size - 1);
      while (identityClasses[i] != null) {
        i = (i + 1) & (size - 1);
      }
      identityHashes[i] = h;
      identityClasses[i] = type;
    }
  }

  @Benchmark
  @OperationsPerInvocation(LOOKUPS)
  public int hashSetHits() {
    int found = 0;
    for (Class<?> type : hits) {
      found += hashSet.contains(type) ? 1 : 0;
    }
    return found;
  }

  @Benchmark
  @OperationsPerInvocation(LOOKUPS)
  public int hashSetMisses() {
    int found = 0;
    for (Class<?> type : misses) {
      found += hashSet.contains(type) ? 1 : 0;
    }
    return found;
  }

  @Benchmark
  @OperationsPerInvocation(LOOKUPS)
  public int classIndexHits() {
    int found = 0;
    for (Class<?> type : hits) {
      found += classIndex.contains(type) ? 1 : 0;
    }
    return found;
  }

  @Benchmark
  @OperationsPerInvocation(LOOKUPS)
  public int classIndexMisses() {
    int found = 0;
    for (Class<?> type : misses) {
      found += classIndex.contains(type) ? 1 : 0;
    }
    return found;
  }

  @Benchmark
  @OperationsPerInvocation(LOOKUPS)
  public int linearScanHits() {
    int found = 0;
    for (Class<?> type : hits) {
      found += linearContains(trusted, type) ? 1 : 0;
    }
    return found;
  }

  @Benchmark
  @OperationsPerInvocation(LOOKUPS)
  public int linearScanMisses() {
    int found = 0;
    for (Class<?> type : misses) {
      found += linearContains(trusted, type) ? 1 : 0;
    }
    return found;
  }

  @Benchmark
  @OperationsPerInvocation(LOOKUPS)
  public int weakClassIndexHits() {
    int found = 0;
    for (Class<?> type : hits) {
      found += weakClassIndex.contains(type) ? 1 : 0;
    }
    return found;
  }

  @Benchmark
  @OperationsPerInvocation(LOOKUPS)
  public int weakClassIndexMisses() {
    int found = 0;
    for (Class<?> type : misses) {
      found += weakClassIndex.contains(type) ? 1 : 0;
    }
    return found;
  }

  @Benchmark
  @OperationsPerInvocation(LOOKUPS)
  public int identityHashHits() {
    int found = 0;
    for (Class<?> type : hits) {
      found += identityContains(type) ? 1 : 0;
    }
    return found;
  }

  @Benchmark
  @OperationsPerInvocation(LOOKUPS)
  public int identityHashMisses() {
    int found = 0;
    for (Class<?> type : misses) {
      found += identityContains(type) ? 1 : 0;
    }
    return found;
  }

  private boolean identityContains(Class<?> type) {
    int[] hashes = identityHashes;
    Class<?>[] classes = identityClasses;
    int h = identityHash(type);
    int mask = hashes.length - 1;
    for (int probes = 0; probes <= mask; probes++) {
      int i = (h + probes) & mask;
      Class<?> candidate = classes[i];
      if (candidate == null) {
        return false;
      }
      if (candidate == type) {
        return true;
      }
    }
    return false;
  }

  private static int identityHash(Class<?> type) {
    return HashingUtils.hashSpread(System.identityHashCode(type));
  }

  private static boolean linearContains(Class<?>[] classes, Class<?> type) {
    for (Class<?> candidate : classes) {
      if (candidate == type) {
        return true;
      }
    }
    return false;
  }
}
