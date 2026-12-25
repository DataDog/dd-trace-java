package org.example;

import static org.testng.Assert.fail;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

public class TestParallelDataProviderEfd {

  private static final ConcurrentHashMap<String, AtomicInteger> EXECUTIONS =
      new ConcurrentHashMap<>();

  public static void reset() {
    EXECUTIONS.clear();
  }

  @DataProvider(name = "parallelData", parallel = true)
  public static Object[][] parallelData() {
    return new Object[][] {{"first"}, {"second"}};
  }

  @Test(dataProvider = "parallelData")
  public void test_parallel_data_provider(String value) {
    if (EXECUTIONS.computeIfAbsent(value, key -> new AtomicInteger()).incrementAndGet() == 1) {
      fail("first attempt failed for " + value);
    }
  }
}
