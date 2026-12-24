package com.datadog.iast.util;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class NonBlockingSemaphoreTest {

  private static final int THREADS = 100;

  @TableTest({
    "scenario    | permitCount",
    "one permit  | 1          ",
    "two permits | 2          "
  })
  void testThatTheSemaphoreControlsAccessToASharedResource(int permitCount)
      throws InterruptedException, ExecutionException {
    // given
    NonBlockingSemaphore semaphore = NonBlockingSemaphore.withPermitCount(permitCount);
    CountDownLatch latch = new CountDownLatch(THREADS);

    // when
    int acquired =
        acquireConcurrently(() -> {
          latch.countDown();
          if (semaphore.acquire()) {
            MILLISECONDS.sleep(100);
            semaphore.release();
            return 1;
          }
          return 0;
        });

    // then
    assertTrue(acquired >= permitCount, "acquired " + acquired);
    assertTrue(acquired < THREADS, "acquired " + acquired);
    assertEquals(permitCount, semaphore.available());
  }

  @TableTest({
    "scenario    | permitCount",
    "one permit  | 1          ",
    "two permits | 2          "
  })
  void thereIsResourceStarvationIfTheSemaphoreIsNotReleased(int permitCount)
      throws InterruptedException, ExecutionException {
    // given
    NonBlockingSemaphore semaphore = NonBlockingSemaphore.withPermitCount(permitCount);
    CountDownLatch latch = new CountDownLatch(THREADS);

    // when
    int acquired =
        acquireConcurrently(() -> {
          latch.countDown();
          if (semaphore.acquire()) {
            MILLISECONDS.sleep(100);
            return 1;
          }
          return 0;
        });

    // then
    assertEquals(permitCount, acquired);
    assertEquals(0, semaphore.available());
  }

  @TableTest({
    "scenario    | permitCount",
    "one permit  | 1          ",
    "two permits | 2          "
  })
  void canNeverAcquireMorePermitsThanTheTotal(int permitCount) {
    // given
    NonBlockingSemaphore semaphore = NonBlockingSemaphore.withPermitCount(permitCount);

    // when
    boolean acquired = semaphore.acquire(permitCount + 1);

    // then
    assertFalse(acquired);
  }

  @TableTest({
    "scenario    | permitCount",
    "one permit  | 1          ",
    "two permits | 2          "
  })
  void canPerformExtraReleases(int permitCount) {
    // given
    NonBlockingSemaphore semaphore = NonBlockingSemaphore.withPermitCount(permitCount);

    // when
    for (int index = 0; index < permitCount * 2; index++) {
      assertEquals(permitCount, semaphore.release());
    }

    // then
    assertEquals(permitCount, semaphore.available());
  }

  @TableTest({
    "scenario    | permitCount",
    "one permit  | 1          ",
    "two permits | 2          "
  })
  void resetHelpsRecoverWhenThereIsStarvation(int permitCount) {
    // given
    NonBlockingSemaphore semaphore = NonBlockingSemaphore.withPermitCount(permitCount);

    // when
    for (int index = 0; index < permitCount; index++) {
      semaphore.acquire();
    }

    // then
    assertEquals(0, semaphore.available());

    // when
    semaphore.reset();

    // then
    assertEquals(permitCount, semaphore.available());
  }

  @Test
  void unlimitedSemaphoreIsAlwaysAvailable() {
    // given
    NonBlockingSemaphore semaphore = NonBlockingSemaphore.unlimited();

    // when
    int acquired = 0;
    for (int index = 0; index < THREADS; index++) {
      acquired += semaphore.acquire() ? 1 : 0;
    }

    // then
    assertEquals(THREADS, acquired);
    assertEquals(Integer.MAX_VALUE, semaphore.available());

    // when
    int availableAfterRelease = semaphore.release();

    // then
    assertEquals(Integer.MAX_VALUE, availableAfterRelease);
    assertEquals(Integer.MAX_VALUE, semaphore.available());

    // when
    semaphore.reset();

    // then
    assertEquals(Integer.MAX_VALUE, semaphore.available());
  }

  @Test
  void cannotCreateASemaphoreWithoutAtLeast1Permit() {
    assertThrows(AssertionError.class, () -> NonBlockingSemaphore.withPermitCount(0));
    assertThrows(AssertionError.class, () -> NonBlockingSemaphore.withPermitCount(-1));
  }

  /** Submits {@link #THREADS} copies of the task to a pool and sums their results. */
  private static int acquireConcurrently(Callable<Integer> task)
      throws InterruptedException, ExecutionException {
    ExecutorService executors = Executors.newFixedThreadPool(THREADS);
    try {
      List<Future<Integer>> futures = new ArrayList<>();
      for (int index = 0; index < THREADS; index++) {
        futures.add(executors.submit(task));
      }
      int acquired = 0;
      for (Future<Integer> future : futures) {
        acquired += future.get();
      }
      return acquired;
    } finally {
      executors.shutdownNow();
    }
  }
}
