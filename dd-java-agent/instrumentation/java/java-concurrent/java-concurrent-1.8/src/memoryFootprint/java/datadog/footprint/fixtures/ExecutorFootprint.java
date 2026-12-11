package datadog.footprint.fixtures;

import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Function;

public final class ExecutorFootprint {
  public static Function<Callable<Integer>, Future<Integer>> submitter(int concurrency) {
    return Executors.newFixedThreadPool(concurrency)::submit;
  }
}
