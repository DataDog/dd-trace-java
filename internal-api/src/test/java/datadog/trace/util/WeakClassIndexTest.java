package datadog.trace.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.util.ClassIndexTest.Fixture;
import datadog.trace.util.ClassIndexTest.IsolatingLoader;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

class WeakClassIndexTest {
  @Test
  void addAndContains() {
    WeakClassIndex index = new WeakClassIndex(4);

    assertTrue(index.add(ArrayList.class));
    assertTrue(index.add(ArrayList.class)); // already present
    assertTrue(index.contains(ArrayList.class));
    assertFalse(index.contains(HashSet.class));
  }

  @Test
  void aClassWithTheSameNameFromAnotherLoaderIsNotMatched() throws Exception {
    WeakClassIndex index = new WeakClassIndex(4);
    index.add(Fixture.class);

    assertFalse(index.contains(IsolatingLoader.defineAgain(Fixture.class)));
  }

  @Test
  void refusesNewClassesWhenEverySlotIsLive() {
    WeakClassIndex index = new WeakClassIndex(1);
    Class<?>[] classes = {
      ArrayList.class, HashSet.class, HashMap.class, String.class, Integer.class, Long.class
    };
    int added = 0;
    for (Class<?> type : classes) {
      if (index.add(type)) {
        added++;
      }
    }

    // every slot is taken by a live class, and those stay findable
    assertEquals(index.numSlots(), added);
    for (int i = 0; i < added; i++) {
      assertTrue(index.contains(classes[i]));
    }
  }

  @Test
  void doesNotKeepAClassLoaderAlive() throws Exception {
    WeakClassIndex index = new WeakClassIndex(1);
    WeakReference<ClassLoader> loader = addClassFromThrowawayLoader(index);

    for (int i = 0; i < 50 && loader.get() != null; i++) {
      System.gc();
      Thread.sleep(20);
    }
    assertNull(loader.get(), "the index kept the class, and so its loader, alive");

    // the unloaded classes' slots are reused
    assertTrue(index.add(ArrayList.class));
    assertTrue(index.add(HashSet.class));
    assertTrue(index.contains(ArrayList.class));
    assertTrue(index.contains(HashSet.class));
  }

  /** Fills every slot with copies of a class, each in its own loader, then drops the loaders. */
  private static WeakReference<ClassLoader> addClassFromThrowawayLoader(WeakClassIndex index)
      throws Exception {
    Class<?> twin = IsolatingLoader.defineAgain(Fixture.class);
    for (int i = 0; i < index.numSlots(); i++) {
      index.add(i == 0 ? twin : IsolatingLoader.defineAgain(Fixture.class));
    }
    return new WeakReference<>(twin.getClassLoader());
  }

  @Test
  void concurrentAddsAreAllFound() throws Exception {
    WeakClassIndex index = new WeakClassIndex(16);
    Class<?>[] classes = {
      ArrayList.class, HashSet.class, HashMap.class, String.class, Integer.class, Long.class
    };
    int threads = 12;
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      List<Future<?>> results = new ArrayList<>();
      for (int t = 0; t < threads; t++) {
        int offset = t;
        results.add(
            pool.submit(() -> {
              start.await();
              for (int i = 0; i < classes.length; i++) {
                index.add(classes[(i + offset) % classes.length]);
              }
              return null;
            }));
      }
      start.countDown();
      for (Future<?> result : results) {
        result.get();
      }
    } finally {
      pool.shutdownNow();
    }
    for (Class<?> type : classes) {
      assertTrue(index.contains(type));
    }
  }
}
