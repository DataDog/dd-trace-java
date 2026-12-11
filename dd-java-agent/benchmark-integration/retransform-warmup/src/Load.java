import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Closed-loop HTTP load with a per-second latency timeline.
 *
 * <p>Usage: java Load.java BASE_URL[,BASE_URL...] CONCURRENCY SECONDS PATH...
 *
 * <p>With several base URLs (one per tenant of a multi-tenant server), thread {@code t} sends to
 * base URL {@code t % count}, so the load spreads evenly across them.
 *
 * <p>Prints one line per second: second, requests, p50, p99, max (ms). Closed-loop load
 * under-reports latency during a stall (coordinated omission), so read throughput and max
 * together with the percentiles.
 */
public class Load {
  public static void main(String[] args) throws Exception {
    String[] bases = args[0].split(",");
    int concurrency = Integer.parseInt(args[1]);
    int seconds = Integer.parseInt(args[2]);
    String[] paths = Arrays.copyOfRange(args, 3, args.length);
    HttpClient client =
        HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build();
    long start = System.nanoTime();
    long end = start + seconds * 1_000_000_000L;
    List<long[][]> perThread = new ArrayList<>();
    Thread[] threads = new Thread[concurrency];
    for (int t = 0; t < concurrency; t++) {
      long[][] samples = new long[2][4_000_000];
      perThread.add(samples);
      final int offset = t;
      final String base = bases[t % bases.length];
      threads[t] =
          new Thread(
              () -> {
                int n = 0;
                int i = offset;
                while (true) {
                  long before = System.nanoTime();
                  if (before >= end) break;
                  HttpRequest req =
                      HttpRequest.newBuilder(URI.create(base + paths[i++ % paths.length]))
                          .header("Accept", "text/html")
                          .build();
                  try {
                    client.send(req, HttpResponse.BodyHandlers.discarding());
                  } catch (Exception e) {
                    // count as a sample anyway; the latency shows the failure time
                  }
                  long after = System.nanoTime();
                  if (n < samples[0].length) {
                    samples[0][n] = after - start;
                    samples[1][n] = after - before;
                    n++;
                  }
                }
                samples[0] = Arrays.copyOf(samples[0], n);
                samples[1] = Arrays.copyOf(samples[1], n);
              });
      threads[t].start();
    }
    for (Thread t : threads) t.join();
    List<List<Long>> buckets = new ArrayList<>();
    for (int s = 0; s <= seconds; s++) buckets.add(new ArrayList<>());
    for (long[][] samples : perThread) {
      for (int k = 0; k < samples[0].length; k++) {
        int s = (int) (samples[0][k] / 1_000_000_000L);
        if (s <= seconds) buckets.get(s).add(samples[1][k]);
      }
    }
    System.out.println("second,requests,p50_ms,p99_ms,max_ms");
    for (int s = 0; s < seconds; s++) {
      List<Long> b = buckets.get(s);
      if (b.isEmpty()) {
        System.out.println(s + ",0,,,");
        continue;
      }
      long[] v = b.stream().mapToLong(Long::longValue).sorted().toArray();
      System.out.printf(
          "%d,%d,%.2f,%.2f,%.2f%n",
          s, v.length, v[v.length / 2] / 1e6, v[(int) (v.length * 0.99)] / 1e6, v[v.length - 1] / 1e6);
    }
  }
}
