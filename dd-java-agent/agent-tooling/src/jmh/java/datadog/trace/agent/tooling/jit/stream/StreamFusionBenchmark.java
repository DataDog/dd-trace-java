package datadog.trace.agent.tooling.jit.stream;

import static java.lang.invoke.MethodType.methodType;

import datadog.instrument.classinject.ClassInjector;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.Blackhole;

/**
 * Stream pipelines with and without fusion, called through non-constant method handles so each
 * pipeline method compiles on its own (as in an application) rather than being inlined into the
 * benchmark loop.
 *
 * <ul>
 *   <li>{@code fused}: the pipelines class loaded through {@link StreamFusionTransformer}, or as
 *       compiled.
 *   <li>{@code source}: trusted sources ({@code ArrayList}, {@code HashMap.values()}) are fused;
 *       {@code unmodifiableList} is not trusted, so with fusion it takes the fallback path, which
 *       measures fusion's per-execution cost on untrusted sources.
 *   <li>{@code pollute}: first runs many other pipeline shapes through the JDK's shared stream
 *       classes, as any application with many pipelines does.
 * </ul>
 *
 * <p>Run with {@code -prof gc} for allocation, on JDK 8 and 17. Results from one laptop (ns/op,
 * unfused -> fused, 16 elements):
 *
 * <pre>
 *                                          JDK 17               JDK 8
 *   filterMapCollect arrayList  clean     61.4 ->  19.8       56.1 ->  42.2
 *   filterMapCollect arrayList  polluted 198.8 ->  20.9      210.3 ->  21.0
 *   sum              arrayList  polluted 119.5 ->  14.2      137.5 ->  13.9
 *   anyMatch         hashMap    polluted 157.4 ->  83.8      139.7 ->  50.1
 * </pre>
 *
 * Fused pipelines allocate only their result (384 -> 24 B for filterMapCollect). The fallback path
 * for untrusted sources shows no systematic cost and no extra allocation, but on JDK 8 with clean
 * profiles results vary widely from fork to fork in both variants; use several forks there.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 3, time = 1)
@Fork(1)
public class StreamFusionBenchmark {
  private static final String PIPELINES = "streamfusion.fixtures.BenchPipelines";

  @Param({"arrayList", "hashMapValues", "unmodifiableList", "libraryMapValues"})
  String source;

  @Param({"false", "true"})
  boolean fused;

  @Param({"false", "true"})
  boolean pollute;

  Collection<Integer> elements;
  MethodHandle filterMapCollect;
  MethodHandle anyMatch;
  MethodHandle sum;
  MethodHandle groupBy;
  MethodHandle toMap;

  @Setup
  public void setup(Blackhole blackhole) throws Exception {
    List<Integer> values = new ArrayList<>();
    for (int i = 0; i < 16; i++) {
      values.add(i * 3);
    }
    switch (source) {
      case "arrayList":
        elements = values;
        break;
      case "hashMapValues":
        Map<Integer, Integer> map = new HashMap<>();
        for (Integer value : values) {
          map.put(value, value);
        }
        elements = map.values();
        break;
      case "libraryMapValues":
        // a map built on AbstractMap, as libraries such as protobuf do: not a trusted JDK class
        Map<Integer, Integer> backing = new HashMap<>();
        for (Integer value : values) {
          backing.put(value, value);
        }
        elements =
            new java.util.AbstractMap<Integer, Integer>() {
              @Override
              public Set<Map.Entry<Integer, Integer>> entrySet() {
                return backing.entrySet();
              }
            }.values();
        break;
      default:
        elements = Collections.unmodifiableList(values);
    }

    Class<?> pipelines;
    if (fused) {
      // the transformer injects its runtime support into the loader, as the agent does
      ClassInjector.enableClassInjection(ByteBuddyAgent.install());
      StreamFusionTransformerTest.TransformingClassLoader loader =
          new StreamFusionTransformerTest.TransformingClassLoader();
      pipelines = loader.loadClass(PIPELINES);
      if (loader.rewrittenClasses == 0) {
        throw new IllegalStateException(
            "fused variant was not rewritten; check ASM on the classpath");
      }
    } else {
      pipelines = Class.forName(PIPELINES);
    }
    MethodHandles.Lookup lookup = MethodHandles.publicLookup();
    filterMapCollect =
        lookup.findStatic(pipelines, "filterMapCollect", methodType(List.class, Collection.class));
    anyMatch =
        lookup.findStatic(pipelines, "anyMatch", methodType(boolean.class, Collection.class));
    sum = lookup.findStatic(pipelines, "sum", methodType(long.class, Collection.class));
    groupBy = lookup.findStatic(pipelines, "groupBy", methodType(Map.class, Collection.class));
    toMap = lookup.findStatic(pipelines, "toMap", methodType(Map.class, Collection.class));

    if (pollute) {
      pollute(blackhole);
    }
  }

  /** Many distinct pipeline shapes through the JDK's shared stream classes. */
  static void pollute(Blackhole blackhole) {
    List<Integer> ints = new ArrayList<>();
    for (int i = 0; i < 16; i++) {
      ints.add(i);
    }
    List<String> strings = Arrays.asList("a", "bb", "ccc", "dddd", "eeeee", "f");
    Set<Long> longs = new HashSet<>();
    for (long i = 0; i < 16; i++) {
      longs.add(i * 7);
    }
    for (int rep = 0; rep < 20_000; rep++) {
      blackhole.consume(
          ints.stream().filter(x -> x % 2 == 0).map(x -> x * 3).collect(Collectors.toList()));
      blackhole.consume(
          ints.stream()
              .map(String::valueOf)
              .filter(s -> s.length() > 1)
              .collect(Collectors.toList()));
      blackhole.consume(
          strings.stream()
              .filter(s -> s.startsWith("c"))
              .map(String::length)
              .collect(Collectors.toList()));
      blackhole.consume(strings.stream().map(String::toUpperCase).collect(Collectors.toSet()));
      blackhole.consume(longs.stream().filter(l -> l > 20).mapToLong(Long::longValue).sum());
      blackhole.consume(longs.stream().map(l -> l + 1).anyMatch(l -> l == 99));
      blackhole.consume(strings.stream().mapToLong(String::length).sum());
      blackhole.consume(ints.stream().anyMatch(x -> x > 100));
      blackhole.consume(strings.stream().collect(Collectors.joining()));
      blackhole.consume(ints.stream().collect(Collectors.groupingBy(x -> x % 3)));
      blackhole.consume(strings.stream().collect(Collectors.groupingBy(String::length)));
      blackhole.consume(longs.stream().collect(Collectors.groupingBy(l -> l > 50)));
      blackhole.consume(ints.stream().collect(Collectors.toMap(x -> x, x -> x * 2)));
      blackhole.consume(strings.stream().collect(Collectors.toMap(s -> s, String::length)));
      blackhole.consume(longs.stream().collect(Collectors.toMap(l -> l + 1, l -> l)));
    }
  }

  @Benchmark
  public List<?> filterMapCollect() throws Throwable {
    return (List<?>) filterMapCollect.invokeExact(elements);
  }

  @Benchmark
  public boolean anyMatch() throws Throwable {
    return (boolean) anyMatch.invokeExact(elements);
  }

  @Benchmark
  public long sum() throws Throwable {
    return (long) sum.invokeExact(elements);
  }

  @Benchmark
  public Map<?, ?> groupBy() throws Throwable {
    return (Map<?, ?>) groupBy.invokeExact(elements);
  }

  @Benchmark
  public Map<?, ?> toMap() throws Throwable {
    return (Map<?, ?>) toMap.invokeExact(elements);
  }
}
