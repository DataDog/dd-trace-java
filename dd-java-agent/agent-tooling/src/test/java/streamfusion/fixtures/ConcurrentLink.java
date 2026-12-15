package streamfusion.fixtures;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;

/**
 * Many threads hit fused sites that have never been linked, at the same instant (racing bootstrap
 * methods).
 */
public class ConcurrentLink {
  static List<Integer> site1(List<Integer> l) {
    return l.stream().filter(x -> x % 2 == 0).map(x -> x + 1).collect(Collectors.toList());
  }

  static boolean site2(List<Integer> l) {
    return l.stream().anyMatch(x -> x > 100);
  }

  static String site3(String s) {
    return s.chars().mapToObj(c -> String.valueOf((char) c)).collect(Collectors.joining());
  }

  /** Returns the distinct results seen by all threads; one entry when linking is race-safe. */
  public static Set<String> run() throws Exception {
    int threads = 32;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CyclicBarrier go = new CyclicBarrier(threads);
    List<Future<String>> fs = new ArrayList<>();
    for (int t = 0; t < threads; t++) {
      fs.add(
          pool.submit(() -> {
            List<Integer> l = new ArrayList<>(Arrays.asList(1, 2, 3, 4, 5, 6));
            go.await();
            return site1(l) + " " + site2(l) + " " + site3("abc");
          }));
    }
    Set<String> results = new TreeSet<>();
    for (Future<String> f : fs) {
      try {
        results.add(f.get());
      } catch (ExecutionException e) {
        results.add("FAILED: " + e.getCause());
      }
    }
    pool.shutdown();
    return results;
  }
}
