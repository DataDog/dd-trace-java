package datadog.trace.util;

import datadog.trace.api.TagMap;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.Blackhole;

/**
 * Benchmark for single-threaded (uncontended) map usage: each thread builds, mutates, reads, and
 * discards its <i>own</i> maps. Models the common tracer pattern of assembling a short-lived map
 * (e.g. span tags) on a single thread.
 *
 * <p>State is per-thread ({@link Scope#Thread}) so no map is ever shared — the read-mostly shared
 * case lives in {@link ImmutableMapBenchmark}, and the contended case in the {@code
 * ConcurrentHashtable} / {@code ThreadSafeMap} suites. Running at {@code @Threads(8)} keeps
 * allocation / GC interactions visible without introducing lock contention.
 *
 * <p>Comparing different Map types:
 *
 * <ul>
 *   <li>(RECOMMENDED) HashMap — fastest general-purpose lookups
 *   <li>(RECOMMENDED) TagMap — preferred for storing tags; excels at primitives, copying, and
 *       builder idioms
 *   <li>TreeMap — when a custom Comparator is needed (see CaseInsensitiveMapBenchmark)
 *   <li>LinkedHashMap — only when insertion-order iteration is required; cost is paid at
 *       construction and in per-entry memory
 *   <li>FlatHashtable — a find-or-create table over self-contained entries (not a general Map: no
 *       arbitrary put/remove). Compared here on the ops it does support — build, get, iterate —
 *       where its self-contained entry stores the value <i>unboxed</i> (one object per key, no
 *       {@code Integer}). Fixed-capacity, so it must be sized to the working set up front.
 * </ul>
 *
 * <p><b>Uncontended synchronization tax.</b> A {@link Collections#synchronizedMap} case is included
 * to measure what synchronization costs when there is <i>no</i> contention: because each thread
 * owns its synchronized map, the monitor is only ever locked by one thread. On JVMs with biased
 * locking (Java &le; 11 by default) repeated same-thread locking should be nearly free; on Java 15+
 * (biased locking disabled by default, JEP 374) it pays the full uncontended CAS. The
 * unsynchronized {@code hashMap} {@code get}/{@code iterate} methods are the in-harness baseline;
 * the tax is the delta to the {@code synchronizedHashMap} equivalents. Comparing across JVM
 * versions at stock flags shows the biased-locking effect. (Results pending a fresh multi-JVM run.)
 *
 * <p>Java 17 results (Apple M1, {@code @Fork(2)}, {@code @Threads(8)}) with the front-loaded {@link
 * BenchmarkUtils#warmUpHashDispatch} pollution design (M ops/s):
 *
 * <pre>{@code
 * create_flatHashtable          183.4   create_hashMap                 104.7
 * create_hashMap_sized          110.3   create_linkedHashMap            57.4
 * create_synchronizedHashMap     52.0   create_tagMap                  103.6
 * create_tagMap_via_ledger       76.2   create_treeMap                  34.6
 *
 * clone_tagMap                  301.8   clone_treeMap                  101.5
 * clone_hashMap                  61.2   clone_synchronizedHashMap       54.9
 * clone_linkedHashMap            50.8   (clone B/op: tagMap 208, hashMap 488,
 *                                        linkedHashMap 536, treeMap 480)
 *
 * get_flatHashtable             1583.7  get_hashMap                    1352.1
 * get_synchronizedHashMap        843.2
 *
 * iterate_flatHashtable          182.6  iterate_hashMap                 106.3
 * iterate_synchronizedHashMap     93.2
 * }</pre>
 *
 * <p>Key findings:
 *
 * <ul>
 *   <li>{@code flatHashtable} dominates {@code create}, {@code get}, and {@code iterate} — the
 *       unboxed, self-contained entry and comparison-free insert pay off, consistent with every
 *       other FlatHashtable comparison in this module.
 *   <li>{@code tagMap} clone (301.8M) is ~4.9x {@code hashMap} clone (61.2M) — the same story
 *       {@link datadog.trace.api.TagMapAccessBenchmark} reports, by design ({@code TagMap} clone is
 *       a purpose-built fast path).
 *   <li>The uncontended synchronization tax is visible even with no contention, consistent with
 *       Java 15+'s biased locking being disabled by default (JEP 374): {@code get_hashMap}
 *       (1352.1M) → {@code get_synchronizedHashMap} (843.2M) is a ~38% hit, and {@code iterate}
 *       (106.3M → 93.2M) is ~12%.
 * </ul>
 */
@Fork(2)
@Warmup(iterations = 2)
@Measurement(iterations = 3)
@Threads(8)
@State(Scope.Thread)
public class SingleThreadedMapBenchmark {
  static final String[] INSERTION_KEYS =
      {"foo", "bar", "baz", "quux", "foobar", "foobaz", "key0", "key1", "key2", "key3"};
  // Distinct String instances so lookups exercise equals(), not identity.
  static final String[] EQUAL_KEYS = newEqualKeys();

  static String[] newEqualKeys() {
    String[] keys = new String[INSERTION_KEYS.length];
    for (int i = 0; i < INSERTION_KEYS.length; ++i) {
      keys[i] = new String(INSERTION_KEYS[i]);
    }
    return keys;
  }

  static void fill(Map<String, Integer> map) {
    for (int i = 0; i < INSERTION_KEYS.length; ++i) {
      map.put(INSERTION_KEYS[i], i);
    }
  }

  static TagMap fillTagMap(TagMap map) {
    for (int i = 0; i < INSERTION_KEYS.length; ++i) {
      // primitive support
      map.set(INSERTION_KEYS[i], i);
    }
    return map;
  }

  // FlatHashtable is a find-or-create table over self-contained entries — no arbitrary put/remove,
  // so only the comparable ops appear here: build (via the comparison-free insert of distinct
  // keys),
  // get, and iterate. Its entry carries the value UNBOXED (no Integer), one object per key.
  static final class IntEntry {
    final String key;
    final int value;

    IntEntry(String key, int value) {
      this.key = key;
      this.value = value;
    }
  }

  static final class IntEntryKeyStrategy extends FlatHashtable.EntryStrategy<IntEntry, String> {
    // Canonical exact-typed singleton: one instance, private ctor => the static-poly discipline is
    // enforced by the class, not left to each caller to declare correctly.
    static final IntEntryKeyStrategy INSTANCE = new IntEntryKeyStrategy();

    private IntEntryKeyStrategy() {
    }

    @Override
    public boolean matches(IntEntry entry, String key) {
      return key.equals(entry.key);
    }

    @Override
    public long hashOf(IntEntry entry) {
      // consistent with the default hashKey
      return entry.key.hashCode();
    }
  }

  // --- CHA-defeat decoys ---------------------------------------------------------------------
  // Never used to build a table; loaded (in setUp) only so MatchingStrategy.matches and .hashKey
  // each have >=2 concrete implementors. That denies C2 the single-implementor CHA devirtualization
  // of matchStrat.hashKey/matches inside get(). If the strategy calls still inline afterward, the
  // win is structural (the constant INSTANCE's exact type propagated through the inlined get), not
  // a
  // CHA bet that would deopt when a second subclass loads.
  // Second matches impl -> MatchingStrategy.matches is polymorphic.
  static final class DecoyMatchStrategy extends FlatHashtable.EntryStrategy<IntEntry, String> {
    static final DecoyMatchStrategy INSTANCE = new DecoyMatchStrategy();

    private DecoyMatchStrategy() {
    }

    @Override
    public boolean matches(IntEntry entry, String key) {
      // deliberately different body from IntEntryKeyStrategy
      return key == entry.key;
    }

    @Override
    public long hashOf(IntEntry entry) {
      return entry.key.hashCode();
    }
  }

  // Overrides hashKey -> MatchingStrategy.hashKey is polymorphic too (default + this override).
  static final class DecoyHashKeyStrategy extends FlatHashtable.EntryStrategy<IntEntry, String> {
    static final DecoyHashKeyStrategy INSTANCE = new DecoyHashKeyStrategy();

    private DecoyHashKeyStrategy() {
    }

    @Override
    public long hashKey(String key) {
      return key.length();
    }

    @Override
    public boolean matches(IntEntry entry, String key) {
      return key.equals(entry.key);
    }

    @Override
    public long hashOf(IntEntry entry) {
      return entry.key.length();
    }
  }

  // Referenced only so these three concrete implementors load at benchmark class-init, before the
  // hot method compiles — see the CHA-defeat note above.
  @SuppressWarnings("unused")
  static final Object[] CHA_DEFEAT =
      {IntEntryKeyStrategy.INSTANCE, DecoyMatchStrategy.INSTANCE, DecoyHashKeyStrategy.INSTANCE};

  static IntEntry[] newFilledFlat() {
    // Sized to the key count (FlatHashtable is fixed-capacity, no resize): load factor <= 0.5.
    IntEntry[] table = FlatHashtable.create(INSERTION_KEYS.length, IntEntry[]::new);
    for (int i = 0; i < INSERTION_KEYS.length; ++i) {
      FlatHashtable.insert(table, new IntEntry(INSERTION_KEYS[i], i), IntEntryKeyStrategy.INSTANCE);
    }
    return table;
  }

  // Per-thread prebuilt maps for the read + clone benchmarks (built once per trial, per thread).
  HashMap<String, Integer> hashMap;
  Map<String, Integer> synchronizedHashMap;
  TreeMap<String, Integer> treeMap;
  LinkedHashMap<String, Integer> linkedHashMap;
  TagMap tagMap;
  IntEntry[] flatTable;
  int index = 0;

  // Front-load pollution once per trial, entirely before JMH's warmup starts: JMH
  // injects the Blackhole straight into this setup method, so no per-benchmark
  // scratch state is needed.
  @Setup(Level.Trial)
  public void setUp(Blackhole bh) {
    BenchmarkUtils.warmUpHashDispatch(bh);

    hashMap = new HashMap<>();
    fill(hashMap);
    synchronizedHashMap = Collections.synchronizedMap(new HashMap<>(hashMap));
    treeMap = new TreeMap<>();
    fill(treeMap);
    linkedHashMap = new LinkedHashMap<>();
    fill(linkedHashMap);
    tagMap = fillTagMap(TagMap.create());
    flatTable = newFilledFlat();
  }

  String nextLookupKey() {
    if (++index >= EQUAL_KEYS.length) {
      index = 0;
    }
    return EQUAL_KEYS[index];
  }

  // ---- construction: build cost + allocation ----
  @Benchmark
  public Map<String, Integer> create_hashMap() {
    HashMap<String, Integer> map = new HashMap<>();
    fill(map);
    return map;
  }

  @Benchmark
  public Map<String, Integer> create_hashMap_sized() {
    // Sizing is preferable for large maps, but in practice most of our maps fall within the
    // default.
    HashMap<String, Integer> map = new HashMap<>(INSERTION_KEYS.length);
    fill(map);
    return map;
  }

  @Benchmark
  public Map<String, Integer> create_synchronizedHashMap() {
    Map<String, Integer> map = Collections.synchronizedMap(new HashMap<>());
    fill(map);
    return map;
  }

  @Benchmark
  public TreeMap<String, Integer> create_treeMap() {
    TreeMap<String, Integer> map = new TreeMap<>();
    fill(map);
    return map;
  }

  @Benchmark
  public LinkedHashMap<String, Integer> create_linkedHashMap() {
    LinkedHashMap<String, Integer> map = new LinkedHashMap<>();
    fill(map);
    return map;
  }

  @Benchmark
  public TagMap create_tagMap() {
    return fillTagMap(TagMap.create());
  }

  @Benchmark
  public TagMap create_tagMap_via_ledger() {
    TagMap.Ledger ledger = TagMap.ledger();
    for (int i = 0; i < INSERTION_KEYS.length; ++i) {
      // primitive support
      ledger.set(INSERTION_KEYS[i], i);
    }
    return ledger.build();
  }

  @Benchmark
  public IntEntry[] create_flatHashtable() {
    return newFilledFlat();
  }

  // ---- copy ----
  @Benchmark
  public Map<String, Integer> clone_hashMap() {
    return new HashMap<>(hashMap);
  }

  @Benchmark
  public Map<String, Integer> clone_synchronizedHashMap() {
    return Collections.synchronizedMap(new HashMap<>(synchronizedHashMap));
  }

  @Benchmark
  public TreeMap<String, Integer> clone_treeMap() {
    TreeMap<String, Integer> map = new TreeMap<>();
    map.putAll(treeMap);
    return map;
  }

  @Benchmark
  public LinkedHashMap<String, Integer> clone_linkedHashMap() {
    return new LinkedHashMap<>(linkedHashMap);
  }

  @Benchmark
  public TagMap clone_tagMap() {
    return tagMap.copy();
  }

  // ---- read: unsynchronized baseline vs uncontended synchronized (biased-locking story) ----
  @Benchmark
  public Integer get_hashMap() {
    return hashMap.get(nextLookupKey());
  }

  @Benchmark
  public Integer get_synchronizedHashMap() {
    return synchronizedHashMap.get(nextLookupKey());
  }

  @Benchmark
  public IntEntry get_flatHashtable() {
    return FlatHashtable.get(flatTable, nextLookupKey(), IntEntryKeyStrategy.INSTANCE);
  }

  @Benchmark
  public void iterate_hashMap(Blackhole blackhole) {
    for (Map.Entry<String, Integer> entry : hashMap.entrySet()) {
      blackhole.consume(entry.getKey());
      blackhole.consume(entry.getValue());
    }
  }

  @Benchmark
  public void iterate_synchronizedHashMap(Blackhole blackhole) {
    // Collections.synchronizedMap requires the caller to synchronize during iteration; this is the
    // correct usage and measures one (uncontended) monitor acquire around the traversal.
    synchronized (synchronizedHashMap) {
      for (Map.Entry<String, Integer> entry : synchronizedHashMap.entrySet()) {
        blackhole.consume(entry.getKey());
        blackhole.consume(entry.getValue());
      }
    }
  }

  @Benchmark
  public void iterate_flatHashtable(Blackhole blackhole) {
    // Context-passing forEach: blackhole rides through as context, so the lambda doesn't capture.
    FlatHashtable.forEach(flatTable, blackhole, (bh, e) -> {
      bh.consume(e.key);
      bh.consume(e.value);
    });
  }
}
