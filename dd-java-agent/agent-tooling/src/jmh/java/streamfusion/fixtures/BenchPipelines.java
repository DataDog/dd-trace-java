package streamfusion.fixtures;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Pipelines measured by {@code StreamFusionBenchmark}, loaded both untransformed and transformed.
 * Elements are small {@code Integer}s (inside the boxing cache), so allocation measures the
 * pipelines themselves.
 */
public final class BenchPipelines {
  private BenchPipelines() {}

  public static List<Integer> filterMapCollect(Collection<Integer> source) {
    return source.stream().filter(x -> x % 3 == 1).map(x -> x + 1).collect(Collectors.toList());
  }

  /** No element matches, so the whole source is scanned. */
  public static boolean anyMatch(Collection<Integer> source) {
    return source.stream().anyMatch(x -> x > 1000);
  }

  public static long sum(Collection<Integer> source) {
    return source.stream().mapToLong(x -> x).sum();
  }

  public static Map<Integer, List<Integer>> groupBy(Collection<Integer> source) {
    return source.stream().collect(Collectors.groupingBy(x -> x % 4));
  }

  public static Map<Integer, Integer> toMap(Collection<Integer> source) {
    return source.stream().collect(Collectors.toMap(x -> x, x -> x + 1));
  }
}
