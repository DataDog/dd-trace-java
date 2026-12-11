package datadog.trace.util;

import static java.util.concurrent.TimeUnit.MICROSECONDS;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OperationsPerInvocation;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.Blackhole;

/**
 * Compares {@link Hashtable.D2} against equivalent {@link HashMap} usage for add, update, and
 * iterate operations.
 *
 * <p>Each benchmark thread owns its own map ({@link Scope#Thread}), but a non-trivial thread count
 * is used so allocation/GC pressure surfaces in the throughput numbers — that pressure is the main
 * thing Hashtable is built to avoid.
 *
 * <ul>
 *   <li><b>add</b> — clear the map then re-insert N fresh entries
 *       ({@code @OperationsPerInvocation(N_KEYS)}). Captures the steady-state cost of building up a
 *       map.
 *   <li><b>update</b> — for an existing key, increment a counter. Hashtable does {@code get} +
 *       field mutation (no allocation); HashMap uses {@code merge(k, 1L, Long::sum)}, the idiomatic
 *       Java 8+ way, which still allocates a {@code Long} per call.
 *   <li><b>iterate</b> — walk every entry and consume its key + value.
 * </ul>
 *
 * <p>The D2 variants additionally pay for a composite-key wrapper allocation in the HashMap path
 * (Java has no built-in tuple-as-key) — D2 sidesteps it by taking both key parts directly.
 *
 * <p><b>Update</b> is where Hashtable dominates: D2 is ~26x faster on JDK 8 (see the Java 17 rerun
 * below for a narrower but still decisive margin), because the HashMap path allocates per call.
 * Measured with {@code -prof gc} on Zulu 17, {@code update_hashMap} allocates 48.000 ± 0.001 B/op,
 * which decomposes exactly: 24 for the boxed {@code Long} and 24 for the {@code Key2} wrapper
 * (12-byte header, two references, one {@code int}). {@code update_hashtable} allocates ≈0 B/op.
 * Collections over the run were 890 against none.
 *
 * <p>That 48 also answers a common assumption: escape analysis does <i>not</i> eliminate the
 * temporary {@code Key2}, even though every key in this benchmark is already present and the
 * wrapper is discarded immediately. C2 assigns one escape state per allocation site rather than per
 * path, and {@code merge} stores the key into a {@code Node} on the absent branch, so the
 * allocation is GlobalEscape for the whole compiled method. Eliminating it would require
 * specializing the present and absent cases separately, which HotSpot does not do. (The wrapper's
 * hash uses {@link HashingUtils#hash(Object, Object)} rather than {@code Objects.hash}, whose
 * varargs array would otherwise add a third 24-byte allocation per lookup and handicap the
 * baseline.)
 *
 * <p>Like D1, this is the headline case for {@code Hashtable}: a simple counter/tally with a
 * primitive value is exactly where HashMap's autoboxing tax bites hardest. <b>Add</b> is ~3x faster
 * for D2 (Hashtable sidesteps the {@code Key2} allocation). <b>Iterate</b> is essentially a wash on
 * JDK 8, though not on Java 17 (see below). <code>
 * MacBook M1 8 threads (Java 8)
 *
 * Benchmark                                Mode  Cnt     Score     Error   Units
 * HashtableD2Benchmark.add_hashMap        thrpt    6    77.082 ±  72.278  ops/us
 * HashtableD2Benchmark.add_hashtable      thrpt    6   216.813 ± 413.236  ops/us
 *
 * HashtableD2Benchmark.update_hashMap     thrpt    6    56.077 ±  23.716  ops/us
 * HashtableD2Benchmark.update_hashtable   thrpt    6  1445.868 ± 157.705  ops/us
 *
 * HashtableD2Benchmark.iterate_hashMap    thrpt    6    19.508 ±   0.760  ops/us
 * HashtableD2Benchmark.iterate_hashtable  thrpt    6    16.968 ±   0.371  ops/us
 * </code>
 *
 * <p>Rerun with {@link BenchmarkUtils#warmUpHashDispatch} added to {@code D2State.setUp()} (same
 * machine/JVM/config): results were noisy and inconsistent with a clean pollution story —
 * add_hashMap actually rose (77→103), while add_hashtable fell sharply (217→118, error bars wider
 * than the mean both times); update_hashtable fell (1446→1225) and both iterate numbers fell
 * (19.5→15.4, 17.0→13.1). As with {@link HashtableD1Benchmark}, {@code *_hashtable} is expected to
 * be a no-op here: {@link Hashtable.D2.Entry#hash} and {@link Hashtable.D2.Entry#matches} are call
 * sites private to {@code Hashtable.java}, structurally distinct from {@code
 * java.util.HashMap}/{@code HashSet}'s internal dispatch call sites — pollution cannot reach them.
 * It is equally a no-op for {@code *_hashMap}: {@code Key2} is a final class and every lookup key
 * is built at the call site with {@code new Key2(...)}, so C2 has an exact type either way and
 * devirtualizes {@code hashCode()}/{@code equals()} without consulting the polluted profile.
 * Pollution therefore cannot explain a move on either side. With the JDK and machine held constant,
 * what remains is uncontrolled run-to-run variation. The comparison in {@link HashtableD1Benchmark}
 * reduced setup from eight passes to one without a detectable throughput change. Both runs still
 * included a pass, so its effect on GC state or throughput remains untested. Treat these two runs
 * as not directly comparable on absolute numbers. The <b>relative</b> conclusion (D2 dominates
 * {@code update}, leads {@code add} on JDK 8 by avoiding the {@code Key2} allocation, ties on
 * {@code iterate}) is unchanged either way.
 *
 * <p>Separately rerun on Zulu 17.0.7 (native AArch64, same machine, pollution wiring unchanged).
 * JMH auto-detected the cheap "compiler" Blackhole mode on Java 17 (its log explicitly warns that
 * Blackhole-mode differences between JVMs can swing results significantly), which JDK 8 cannot use
 * — so absolute numbers below are <b>not</b> comparable to the JDK 8 tables above; only within-run
 * ratios are, since both benchmark methods in a given run get identical Blackhole treatment.
 * ops/us, 8 threads:
 *
 * <pre>{@code
 * Benchmark            ops/us            B/op   gc.count
 * add_hashMap         987.3 ± 322.9      56.0       1797
 * add_hashtable      1163.6 ± 143.5      40.0       1709
 * update_hashMap      427.9 ±  64.0      48.0        890
 * update_hashtable   2346.8 ±  31.7       ~0          ~0
 * iterate_hashMap      19.8 ±   0.5      40.0         76
 * iterate_hashtable    71.7 ±   2.1       ~0          ~0
 * }</pre>
 *
 * <p>These numbers postdate the switch from {@code Objects.hash} to {@link
 * HashingUtils#hash(Object, Object)} in {@code Key2}, which removed a varargs {@code Object[]} per
 * key construction. Earlier tables in this file predate it and had the HashMap baseline carrying
 * that extra 24 B/op.
 *
 * <p>Allocation decomposes exactly. {@code add_hashMap} at 56 B/op is a {@code Key2} (24) plus a
 * {@code HashMap.Node} (32), with no box because {@code (long) i} for {@code i < 128} hits the
 * {@code Long.valueOf} cache. {@code update_hashMap} at 48 B/op is a boxed {@code Long} (24) plus
 * the {@code Key2} (24) — see the escape-analysis note above. Both hashtable paths that avoid the
 * wrapper allocate nothing on {@code update} and {@code iterate}.
 *
 * <p>{@code update_hashtable} wins by ~5.5x — down from ~26x on JDK 8, and also down from the
 * ~11.6x this file previously reported. The difference is the {@code Objects.hash} fix: removing
 * that varargs {@code Object[]} took 24 B/op off {@code update_hashMap} and roughly doubled its
 * throughput (196.7 to 427.9). {@code iterate_hashtable} wins ~3.6x, flipping JDK 8's wash —
 * HashMap's {@code entrySet()} iterator does more per-entry work than a modern JIT's allocation
 * improvements erase.
 *
 * <p>{@code add} is a tie (1163.6 vs 987.3; the hashtable leads on the means but {@code
 * add_hashMap}'s interval is ±322.9, so the two overlap), where this file previously claimed a
 * ~1.8x hashtable win. That claim was an artifact of the varargs allocation in the old {@code Key2}
 * constructor; with it gone the two are indistinguishable on the insert path, which makes sense —
 * both allocate one entry per insert.
 *
 * <p>Net takeaway, consistent with {@link HashtableD1Benchmark}: {@code Hashtable} is a strong
 * substitute for {@code HashMap} for counter/tally use cases with a primitive value, where avoiding
 * the per-update boxing pays off even on a JVM with much better allocation handling than JDK 8 had.
 * For D2 specifically, avoiding the composite-key wrapper pays off on {@code update} and {@code
 * iterate} — but not on {@code add}, contrary to what this file said before the baseline was fixed.
 */
@Fork(2)
@Warmup(iterations = 2)
@Measurement(iterations = 3)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(MICROSECONDS)
@Threads(8)
public class HashtableD2Benchmark {
  static final int N_KEYS = 64;
  static final int CAPACITY = 128;
  static final String[] SOURCE_K1 = new String[N_KEYS];
  static final Integer[] SOURCE_K2 = new Integer[N_KEYS];

  static {
    for (int i = 0; i < N_KEYS; ++i) {
      SOURCE_K1[i] = "key-" + i;
      SOURCE_K2[i] = i * 31 + 17;
    }
  }

  static final class D2Counter extends Hashtable.D2.Entry<String, Integer> {
    long count;

    D2Counter(String k1, Integer k2) {
      super(k1, k2);
    }
  }

  /**
   * Composite key for the HashMap baseline against D2.
   */
  static final class Key2 {
    final String k1;
    final Integer k2;
    final int hash;

    Key2(String k1, Integer k2) {
      this.k1 = k1;
      this.k2 = k2;
      this.hash = HashingUtils.hash(k1, k2);
    }

    @Override
    public boolean equals(Object o) {
      if (!(o instanceof Key2)) {
        return false;
      }
      Key2 other = (Key2) o;
      return Objects.equals(k1, other.k1) && Objects.equals(k2, other.k2);
    }

    @Override
    public int hashCode() {
      return hash;
    }
  }

  /**
   * Reusable iteration consumer — avoids per-call lambda capture allocation.
   */
  static final class BhD2Consumer implements Consumer<D2Counter> {
    Blackhole bh;

    @Override
    public void accept(D2Counter e) {
      bh.consume(e.key1);
      bh.consume(e.key2);
      bh.consume(e.count);
    }
  }

  @State(Scope.Thread)
  public static class D2State {
    Hashtable.D2<String, Integer, D2Counter> table;
    HashMap<Key2, Long> hashMap;
    String[] k1s;
    Integer[] k2s;
    int cursor;
    final BhD2Consumer consumer = new BhD2Consumer();

    // Front-load pollution once per trial, entirely before JMH's warmup starts: JMH
    // injects the Blackhole straight into this setup method, so no per-benchmark
    // scratch state is needed.
    @Setup(Level.Trial)
    public void warmUpPollution(Blackhole bh) {
      BenchmarkUtils.warmUpHashDispatch(bh);
    }

    // Level.Iteration, not Trial: this rebuilds the table and the HashMap, so each iteration must
    // start from a fresh, identically-sized state rather than inheriting mutated counters.
    @Setup(Level.Iteration)
    public void setUp() {
      table = Hashtable.D2.createBounded(D2Counter.class, CAPACITY);
      hashMap = new HashMap<>(CAPACITY);
      k1s = SOURCE_K1;
      k2s = SOURCE_K2;
      for (int i = 0; i < N_KEYS; ++i) {
        table.insert(new D2Counter(k1s[i], k2s[i]));
        hashMap.put(new Key2(k1s[i], k2s[i]), 0L);
      }
      cursor = 0;
    }

    int nextIndex() {
      int i = cursor;
      cursor = (i + 1) & (N_KEYS - 1);
      return i;
    }
  }

  @Benchmark
  @OperationsPerInvocation(N_KEYS)
  public void add_hashtable(D2State s) {
    Hashtable.D2<String, Integer, D2Counter> t = s.table;
    String[] k1s = s.k1s;
    Integer[] k2s = s.k2s;
    t.clear();
    for (int i = 0; i < N_KEYS; ++i) {
      t.insert(new D2Counter(k1s[i], k2s[i]));
    }
  }

  @Benchmark
  @OperationsPerInvocation(N_KEYS)
  public void add_hashMap(D2State s) {
    HashMap<Key2, Long> m = s.hashMap;
    String[] k1s = s.k1s;
    Integer[] k2s = s.k2s;
    m.clear();
    for (int i = 0; i < N_KEYS; ++i) {
      m.put(new Key2(k1s[i], k2s[i]), (long) i);
    }
  }

  @Benchmark
  public long update_hashtable(D2State s) {
    int i = s.nextIndex();
    D2Counter e = s.table.get(s.k1s[i], s.k2s[i]);
    return ++e.count;
  }

  @Benchmark
  public Long update_hashMap(D2State s) {
    int i = s.nextIndex();
    return s.hashMap.merge(new Key2(s.k1s[i], s.k2s[i]), 1L, Long::sum);
  }

  @Benchmark
  public void iterate_hashtable(D2State s, Blackhole bh) {
    s.consumer.bh = bh;
    s.table.forEach(s.consumer);
  }

  /**
   * {@link #iterate_hashtable} with the loop in this frame: a cursor instead of a consumer.
   */
  @Benchmark
  public void iterate_hashtable_cursor(D2State s, Blackhole bh) {
    Cursor<D2Counter> cursor = s.table.cursor();
    for (D2Counter e = cursor.next(); e != null; e = cursor.next()) {
      bh.consume(e.key1);
      bh.consume(e.key2);
      bh.consume(e.count);
    }
  }

  @Benchmark
  public void iterate_hashMap(D2State s, Blackhole bh) {
    for (Map.Entry<Key2, Long> entry : s.hashMap.entrySet()) {
      bh.consume(entry.getKey());
      bh.consume(entry.getValue());
    }
  }
}
