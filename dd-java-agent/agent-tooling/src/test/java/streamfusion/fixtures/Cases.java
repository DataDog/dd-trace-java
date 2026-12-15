package streamfusion.fixtures;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.AbstractCollection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Equivalence cases for stream fusion. Run with and without the agent and diff the output: every
 * observable (result, exception class + message, side-effect log, final source state) must be
 * identical.
 */
/** Equivalence cases for stream fusion; the same code runs untransformed and transformed. */
public class Cases {
  static final List<String> LOG = new ArrayList<>();

  static <T> T log(String s, T v) {
    LOG.add(s);
    return v;
  }

  /**
   * ArrayList subclass overriding stream(): must take the fallback path, with stream() called at
   * the original point.
   */
  static final class LoggingList<E> extends ArrayList<E> {
    LoggingList(Collection<E> c) {
      super(c);
    }

    @Override
    public Stream<E> stream() {
      LOG.add("stream()");
      return super.stream();
    }
  }

  /** Non-JDK collection: fallback; its iterator logs traversal. */
  static final class MyColl extends AbstractCollection<Integer> {
    final List<Integer> d = new ArrayList<>(Arrays.asList(1, 2, 3, 4));

    @Override
    public Iterator<Integer> iterator() {
      LOG.add("iterator()");
      return d.iterator();
    }

    @Override
    public int size() {
      return d.size();
    }
  }

  /** A stream() override that adds an operation: not a plain head, so the real stream runs. */
  static final class MappedStreamList<E> extends ArrayList<E> {
    MappedStreamList(Collection<E> c) {
      super(c);
    }

    @Override
    public Stream<E> stream() {
      LOG.add("stream()+map");
      return super.stream().map(x -> x);
    }
  }

  /** A stream() that returns the same head every time: only its first pipeline can run. */
  static final class SameHeadList<E> extends ArrayList<E> {
    private Stream<E> head;

    SameHeadList(Collection<E> c) {
      super(c);
    }

    @Override
    public Stream<E> stream() {
      if (head == null) {
        head = super.stream();
      }
      return head;
    }
  }

  /**
   * Two pipelines over one reused head: the second throws IllegalStateException at its first
   * operation, after only that operation's argument has run.
   */
  static Object sameHeadTwice(String terminal) {
    Collection<Integer> list = new SameHeadList<>(nums());
    List<Object> out = new ArrayList<>();
    for (int i = 0; i < 2; i++) {
      try {
        if (terminal.equals("collect")) {
          out.add(
              list.stream()
                  .filter(log("filter" + i, (Predicate<Integer>) x -> x > 1))
                  .map(log("map" + i, (Function<Integer, Integer>) x -> x * 2))
                  .collect(Collectors.toList()));
        } else {
          out.add(
              list.stream()
                  .filter(log("filter" + i, (Predicate<Integer>) x -> x > 1))
                  .map(log("map" + i, (Function<Integer, Integer>) x -> x * 2))
                  .anyMatch(log("any" + i, (Predicate<Integer>) x -> x > 4)));
        }
      } catch (IllegalStateException e) {
        out.add(e.getClass().getName() + ": " + e.getMessage());
      }
    }
    return out;
  }

  /** A head closed before the pipeline: its first operation throws, as for a consumed head. */
  static Object closedHead() {
    Collection<Integer> list = new SameHeadList<>(nums());
    list.stream().close();
    return list.stream()
        .filter(log("filter", (Predicate<Integer>) x -> x > 1))
        .anyMatch(log("any", (Predicate<Integer>) x -> x > 4));
  }

  /** A map built on AbstractMap, standing in for library maps such as protobuf's. */
  static final class DelegatingMap<K, V> extends java.util.AbstractMap<K, V> {
    final Map<K, V> delegate;

    DelegatingMap(Map<K, V> delegate) {
      this.delegate = delegate;
    }

    @Override
    public java.util.Set<Map.Entry<K, V>> entrySet() {
      LOG.add("entrySet()");
      return delegate.entrySet();
    }
  }

  static Map<Integer, Integer> filled(Map<Integer, Integer> map) {
    for (int i = 1; i <= 6; i++) {
      map.put(i, i * 10);
    }
    return map;
  }

  static Object entries(Map<Integer, Integer> map) {
    return map.entrySet().stream()
        .map(e -> log("e" + e.getKey(), e.getKey() + e.getValue()))
        .collect(Collectors.toList());
  }

  /** The lambda modifies the map behind a key-set stream during traversal. */
  static Object interfereMap(String kind, String pipeline, int at, Map<Integer, Integer> map) {
    filled(map);
    Consumer<Integer> m =
        x -> {
          if (x != at) {
            return;
          }
          switch (kind) {
            case "put":
              map.put(100, 1000);
              break;
            case "remove":
              map.remove(6);
              break;
            case "clear":
              map.clear();
              break;
            default:
              break;
          }
        };
    Object r;
    if (pipeline.equals("collect")) {
      r =
          map.keySet().stream()
              .filter(x -> {
                LOG.add("k" + x);
                m.accept(x);
                return x % 2 == 0;
              })
              .collect(Collectors.toList());
    } else {
      r =
          map.keySet().stream()
              .anyMatch(x -> {
                LOG.add("q" + x);
                m.accept(x);
                return x == 99;
              });
    }
    return r + " map=" + map;
  }

  static List<Integer> nums() {
    return new ArrayList<>(Arrays.asList(1, 2, 3, 4, 5, 6));
  }

  // ---------- plain shapes over several sources ----------
  static Object filterMapToList(Collection<Integer> c) {
    return c.stream().filter(x -> x % 2 == 0).map(x -> x * 10).collect(Collectors.toList());
  }

  static Object mapToSet(Collection<Integer> c) {
    return c.stream().map(x -> x % 3).collect(Collectors.toSet());
  }

  static Object anyMatch(Collection<Integer> c) {
    return c.stream().anyMatch(x -> log("any" + x, x > 3));
  }

  static Object allMatch(Collection<Integer> c) {
    return c.stream().allMatch(x -> log("all" + x, x < 3));
  }

  static Object noneMatch(Collection<Integer> c) {
    return c.stream().noneMatch(x -> log("none" + x, x == 4));
  }

  static Object findFirst(Collection<Integer> c) {
    return c.stream().filter(x -> log("ff" + x, x > 2)).findFirst();
  }

  static Object findAny(Collection<Integer> c) {
    return c.stream().map(x -> log("fa" + x, x + 1)).findAny();
  }

  static Object forEach(Collection<Integer> c) {
    c.stream().filter(x -> x != 3).forEach(x -> LOG.add("each" + x));
    return "done";
  }

  static Object sumInt(Collection<Integer> c) {
    return c.stream().mapToInt(x -> x * 1_000_000_000).sum();
  } // overflow wraps

  static Object sumLong(Collection<Integer> c) {
    return c.stream().filter(x -> x > 1).mapToLong(x -> (long) x << 40).sum();
  }

  // ---------- collectors taking functions (groupingBy, toMap) ----------
  /** Key logging its hashCode/equals calls: the map operations must match call for call. */
  static final class Key {
    final int v;

    Key(int v) {
      this.v = v;
    }

    @Override
    public int hashCode() {
      LOG.add("h" + v);
      return v;
    }

    @Override
    public boolean equals(Object o) {
      LOG.add("eq" + v);
      return o instanceof Key && ((Key) o).v == v;
    }

    @Override
    public String toString() {
      return "K" + v;
    }
  }

  /** The map plus the classes of the map and of one value: fused results must be the same types. */
  static String typed(Map<?, ?> m) {
    String valueType = m.isEmpty() ? "-" : m.values().iterator().next().getClass().getName();
    return m + " " + m.getClass().getName() + "/" + valueType;
  }

  static Object groupBy(Collection<Integer> c) {
    return typed(
        c.stream().filter(x -> log("g" + x, x > 1)).collect(Collectors.groupingBy(x -> x % 3)));
  }

  static Object groupByArgOrder(Collection<Integer> c) {
    LOG.add("start");
    return typed(
        c.stream()
            .map(log("argF", (Function<Integer, Integer>) x -> log("f" + x, x * 2)))
            .collect(
                Collectors.groupingBy(
                    log("argG", (Function<Integer, Integer>) x -> log("k" + x, x % 4)))));
  }

  static Object groupByNullKey(Collection<Integer> c) {
    return c.stream().collect(Collectors.groupingBy(x -> log("k" + x, x == 4 ? null : x % 2)));
  }

  static Object groupByNullClassifier(Collection<Integer> c) {
    return c.stream()
        .map(x -> log("m" + x, x))
        .collect(Collectors.groupingBy((Function<Integer, Integer>) null));
  }

  static Object groupByKeyCalls(Collection<Integer> c) {
    return typed(c.stream().collect(Collectors.groupingBy(x -> new Key(x % 2))));
  }

  static Object toMapCase(Collection<Integer> c) {
    return typed(
        c.stream().collect(Collectors.toMap(x -> log("k" + x, x % 10), x -> log("v" + x, x * 2))));
  }

  static Object toMapDuplicate(Collection<Integer> c) {
    return c.stream().collect(Collectors.toMap(x -> log("k" + x, x % 2), x -> log("v" + x, x)));
  }

  static Object toMapNullValue(Collection<Integer> c) {
    return c.stream().collect(Collectors.toMap(x -> x, x -> log("v" + x, x == 3 ? null : x)));
  }

  static Object toMapNullKey(Collection<Integer> c) {
    return typed(c.stream().collect(Collectors.toMap(x -> x == 2 ? null : x, x -> x)));
  }

  static Object toMapNullKeyMapper(Collection<Integer> c) {
    return c.stream()
        .map(x -> log("m" + x, x))
        .collect(Collectors.toMap((Function<Integer, Integer>) null, x -> x));
  }

  static Object toMapNullValueMapper(Collection<Integer> c) {
    return c.stream().collect(Collectors.toMap(x -> x, (Function<Integer, Integer>) null));
  }

  /** Collectors over {@code String.chars()}: an int source boxed by {@code mapToObj}. */
  static Object charsGroupingBy(String w) {
    return w.chars()
        .mapToObj(ch -> (char) ch)
        .collect(Collectors.groupingBy(Character::isUpperCase));
  }

  static Object charsToMap(String w) {
    return w.chars().mapToObj(ch -> (char) ch).collect(Collectors.toMap(ch -> ch, ch -> (int) ch));
  }

  static Object toMapKeyCalls(Collection<Integer> c) {
    return typed(c.stream().collect(Collectors.toMap(x -> new Key(x % 3), x -> x)));
  }

  // ---------- String.chars() ----------
  static final Map<Character, String> CODE = new HashMap<>();

  static {
    for (char ch : "ABC".toCharArray()) CODE.put(ch, "2");
    for (char ch : "DEF".toCharArray()) CODE.put(ch, "3");
  }

  /** List.of(...) when the JDK has it (9+), else null so the case is skipped. */
  @SuppressWarnings("unchecked")
  static List<Integer> listOf(Integer... xs) {
    try {
      return (List<Integer>) List.class.getMethod("of", Object[].class).invoke(null, (Object) xs);
    } catch (ReflectiveOperationException e) {
      return null;
    }
  }

  static Object wordCode(String w) {
    return w.chars()
        .mapToObj(c -> CODE.get(Character.toUpperCase((char) c)))
        .collect(Collectors.joining());
  }

  static Object charsToList(String w) {
    return w.chars().mapToObj(c -> (char) c).collect(Collectors.toList());
  }

  static Object charsJoinCharSequence(String w) {
    return w.chars()
        .mapToObj(c -> new StringBuilder().append((char) c).append('|'))
        .collect(Collectors.joining());
  }

  // ---------- evaluation order of argument expressions ----------
  static Object argOrder(Collection<Integer> c) {
    LOG.add("start");
    return c.stream()
        .filter(log("argP", (Predicate<Integer>) x -> log("p" + x, x > 1)))
        .map(log("argF", (Function<Integer, Integer>) x -> log("f" + x, x * 2)))
        .collect(log("argC", Collectors.toList()));
  }

  static Object nullPredicateBeforeLaterArgs(Collection<Integer> c) {
    return c.stream()
        .filter((Predicate<Integer>) null)
        .map(log("argF-must-not-run", (Function<Integer, Integer>) x -> x))
        .collect(Collectors.toList());
  }

  static Object nullSource() {
    List<Integer> none = null;
    return none.stream().map(x -> x).collect(Collectors.toList());
  }

  static Object nullString() {
    String s = null;
    return s.chars().mapToObj(c -> "x").collect(Collectors.joining());
  }

  static Object nullFirstElement() {
    return new ArrayList<>(Arrays.asList(null, 1)).stream().findFirst();
  }

  static Object nullTerminalPredicate(Collection<Integer> c) {
    return c.stream().map(x -> log("m" + x, x)).anyMatch(null);
  }

  static Object throwMidway(Collection<Integer> c) {
    c.stream()
        .forEach(x -> {
          LOG.add("t" + x);
          if (x == 3) throw new IllegalStateException("boom at " + x);
        });
    return "unreachable";
  }

  // ---------- interference (lambda modifies the source) ----------
  static Object interfere(String kind, String pipeline, int at) {
    List<Integer> l = nums();
    Consumer<Integer> m =
        x -> {
          if (x != at) return;
          switch (kind) {
            case "add":
              l.add(100);
              break;
            case "grow":
              for (int i = 0; i < 20; i++) l.add(200 + i);
              break;
            case "removeLast":
              l.remove(l.size() - 1);
              break;
            case "removeFirst":
              l.remove(0);
              break;
            case "clear":
              l.clear();
              break;
            case "set":
              l.set(l.size() - 1, 42);
              break;
            case "removeAdd":
              l.remove(0);
              l.add(7);
              break;
            default:
              break;
          }
        };
    Object r;
    switch (pipeline) {
      case "collect":
        r =
            l.stream()
                .filter(x -> {
                  LOG.add("p" + x);
                  m.accept(x);
                  return x % 2 == 0 || x > 4;
                })
                .map(x -> x * 10)
                .collect(Collectors.toList());
        break;
      case "sum":
        r =
            l.stream()
                .mapToLong(x -> {
                  LOG.add("g" + x);
                  m.accept(x);
                  return x;
                })
                .sum();
        break;
      case "any":
        r =
            l.stream()
                .anyMatch(x -> {
                  LOG.add("q" + x);
                  m.accept(x);
                  return x == 99;
                });
        break;
      case "first":
        r =
            l.stream()
                .filter(x -> {
                  LOG.add("f" + x);
                  m.accept(x);
                  return x > 5;
                })
                .findFirst();
        break;
      default:
        l.stream()
            .forEach(x -> {
              LOG.add("e" + x);
              m.accept(x);
            });
        r = "void";
    }
    return r + " list=" + l;
  }

  // ---------- pipelines in loops and nested in lambdas ----------
  static Object nested(Collection<Integer> c) {
    List<Object> out = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      int k = i;
      out.add(
          c.stream()
              .map(x -> Arrays.asList(x, k).stream().map(y -> y + 1).collect(Collectors.toList()))
              .collect(Collectors.toList()));
    }
    return out;
  }

  // ---------- stream() calls that are not collection sources ----------
  /** {@code ZipFile.stream()} is a {@code java.util} type's stream, but not a collection's. */
  static Object zipEntries() throws IOException {
    File file = File.createTempFile("stream-fusion", ".zip");
    try {
      try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(file))) {
        for (String name : new String[] {"a.txt", "b.class", "c.txt"}) {
          out.putNextEntry(new ZipEntry(name));
          out.closeEntry();
        }
      }
      try (ZipFile zip = new ZipFile(file)) {
        return zip.stream()
            .map(ZipEntry::getName)
            .filter(n -> n.endsWith(".txt"))
            .collect(Collectors.toList());
      }
    } finally {
      file.delete();
    }
  }

  /** Overrides {@code stream()}, and also streams through {@code super.stream()}. */
  static final class SuperStreamList extends ArrayList<Integer> {
    SuperStreamList() {
      super(nums());
    }

    @Override
    public Stream<Integer> stream() {
      LOG.add("override");
      return super.stream();
    }

    /** {@code super.stream()} never runs the override: fusion must not dispatch to it. */
    Object viaSuper() {
      return super.stream().filter(x -> x % 2 == 0).collect(Collectors.toList());
    }

    /** An override whose own pipeline starts at {@code super.stream()}. */
    Object anyViaSuper() {
      return super.stream().anyMatch(x -> x > 4);
    }
  }

  interface Case {
    Object run() throws Exception;
  }

  /** Runs every case once and returns one line per case: result, exception, and side effects. */
  public static String run() throws Exception {
    Map<String, Case> cases = new LinkedHashMap<>();
    Map<String, Supplier<Collection<Integer>>> sources = new LinkedHashMap<>();
    sources.put("ArrayList", Cases::nums);
    if (listOf(1) != null) {
      sources.put("List.of", () -> listOf(1, 2, 3, 4, 5, 6));
      sources.put("List.of(2)", () -> listOf(4, 2));
    }
    sources.put("Arrays.asList", () -> Arrays.asList(1, 2, 3, 4, 5, 6));
    sources.put("HashSet", () -> new HashSet<>(nums()));
    sources.put("LinkedList", () -> new LinkedList<>(nums()));
    sources.put("LoggingList(fallback)", () -> new LoggingList<>(nums()));
    sources.put("MyColl(fallback)", MyColl::new);
    sources.put("MappedStreamList(fallback)", () -> new MappedStreamList<>(nums()));
    sources.put(
        "DelegatingMap.values", () -> new DelegatingMap<>(filled(new LinkedHashMap<>())).values());
    sources.put("unmodifiable(ArrayList)", () -> Collections.unmodifiableList(nums()));
    sources.put(
        "unmodifiable(LoggingList, fallback)",
        () -> Collections.unmodifiableList(new LoggingList<>(nums())));
    sources.put(
        "unmodifiable(MyColl, fallback)", () -> Collections.unmodifiableCollection(new MyColl()));
    sources.put(
        "unmodifiableMap.values",
        () -> Collections.unmodifiableMap(filled(new HashMap<>())).values());
    sources.put("empty", ArrayList::new);
    sources.put("HashMap.keySet", () -> filled(new HashMap<>()).keySet());
    sources.put("HashMap.values", () -> filled(new HashMap<>()).values());
    sources.put("LinkedHashMap.keySet", () -> filled(new LinkedHashMap<>()).keySet());
    sources.put("LinkedHashMap.values", () -> filled(new LinkedHashMap<>()).values());
    for (Map.Entry<String, Supplier<Collection<Integer>>> s : sources.entrySet()) {
      Supplier<Collection<Integer>> src = s.getValue();
      String n = s.getKey();
      cases.put("filterMapToList/" + n, () -> filterMapToList(src.get()));
      cases.put("mapToSet/" + n, () -> mapToSet(src.get()));
      cases.put("anyMatch/" + n, () -> anyMatch(src.get()));
      cases.put("allMatch/" + n, () -> allMatch(src.get()));
      cases.put("noneMatch/" + n, () -> noneMatch(src.get()));
      cases.put("findFirst/" + n, () -> findFirst(src.get()));
      cases.put("findAny/" + n, () -> findAny(src.get()));
      cases.put("forEach/" + n, () -> forEach(src.get()));
      cases.put("sumInt/" + n, () -> sumInt(src.get()));
      cases.put("sumLong/" + n, () -> sumLong(src.get()));
      cases.put("argOrder/" + n, () -> argOrder(src.get()));
      cases.put("nullPredicate/" + n, () -> nullPredicateBeforeLaterArgs(src.get()));
      cases.put("nullTerminalPredicate/" + n, () -> nullTerminalPredicate(src.get()));
      cases.put("throwMidway/" + n, () -> throwMidway(src.get()));
      cases.put("nested/" + n, () -> nested(src.get()));
      cases.put("groupBy/" + n, () -> groupBy(src.get()));
      cases.put("groupByArgOrder/" + n, () -> groupByArgOrder(src.get()));
      cases.put("groupByNullKey/" + n, () -> groupByNullKey(src.get()));
      cases.put("groupByNullClassifier/" + n, () -> groupByNullClassifier(src.get()));
      cases.put("groupByKeyCalls/" + n, () -> groupByKeyCalls(src.get()));
      cases.put("toMap/" + n, () -> toMapCase(src.get()));
      cases.put("toMapDuplicate/" + n, () -> toMapDuplicate(src.get()));
      cases.put("toMapNullValue/" + n, () -> toMapNullValue(src.get()));
      cases.put("toMapNullKey/" + n, () -> toMapNullKey(src.get()));
      cases.put("toMapNullKeyMapper/" + n, () -> toMapNullKeyMapper(src.get()));
      cases.put("toMapNullValueMapper/" + n, () -> toMapNullValueMapper(src.get()));
      cases.put("toMapKeyCalls/" + n, () -> toMapKeyCalls(src.get()));
    }
    for (String w : new String[] {"", "ABC", "abcdef", "AbXz", "héllo", "😀A"}) {
      cases.put("wordCode/" + w, () -> wordCode(w));
      cases.put("charsToList/" + w, () -> charsToList(w));
      cases.put("charsJoinCharSequence/" + w, () -> charsJoinCharSequence(w));
      cases.put("charsGroupingBy/" + w, () -> charsGroupingBy(w));
      cases.put("charsToMap/" + w, () -> charsToMap(w));
    }
    cases.put("entries/HashMap", () -> entries(filled(new HashMap<>())));
    cases.put("entries/LinkedHashMap", () -> entries(filled(new LinkedHashMap<>())));
    for (String kind : new String[] {"none", "put", "remove", "clear"}) {
      for (String p : new String[] {"collect", "any"}) {
        for (int at : new int[] {1, 3, 6}) {
          cases.put(
              "interfereMap/HashMap/" + kind + "/" + p + "@" + at,
              () -> interfereMap(kind, p, at, new HashMap<>()));
          cases.put(
              "interfereMap/LinkedHashMap/" + kind + "/" + p + "@" + at,
              () -> interfereMap(kind, p, at, new LinkedHashMap<>()));
        }
      }
    }
    cases.put("sameHeadTwice/collect", () -> sameHeadTwice("collect"));
    cases.put("sameHeadTwice/any", () -> sameHeadTwice("any"));
    cases.put("closedHead", Cases::closedHead);
    cases.put("zipEntries", Cases::zipEntries);
    cases.put("superStream/collect", () -> new SuperStreamList().viaSuper());
    cases.put("superStream/any", () -> new SuperStreamList().anyViaSuper());
    cases.put("superStream/virtual", () -> filterMapToList(new SuperStreamList()));
    cases.put("nullSource", Cases::nullSource);
    cases.put("nullString", Cases::nullString);
    cases.put("nullFirstElement", Cases::nullFirstElement);
    for (String kind :
        new String[] {
          "none", "add", "grow", "removeLast", "removeFirst", "clear", "set", "removeAdd"
        })
      for (String p : new String[] {"collect", "sum", "any", "first", "forEach"})
        for (int at : new int[] {1, 3, 6})
          cases.put("interfere/" + kind + "/" + p + "@" + at, () -> interfere(kind, p, at));

    StringBuilder out = new StringBuilder();
    for (Map.Entry<String, Case> c : cases.entrySet()) {
      LOG.clear();
      String r;
      try {
        r = String.valueOf(c.getValue().run());
      } catch (Throwable t) {
        r = t.getClass().getName() + ": " + t.getMessage();
      }
      out.append(c.getKey()).append(" => ").append(r).append(" log=").append(LOG).append('\n');
    }
    return out.toString();
  }
}
