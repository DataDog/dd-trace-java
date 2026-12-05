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
  private static final Class<?>[] JDK_CLASSES = {
    ArrayList.class, HashSet.class, HashMap.class, String.class, Integer.class, Long.class
  };

  @Test
  void addAndContains() {
    WeakClassIndex index = new WeakClassIndex(4);

    assertTrue(index.add(ArrayList.class));
    assertTrue(index.add(ArrayList.class)); // already present
    assertTrue(index.contains(ArrayList.class));
    assertFalse(index.contains(HashSet.class));
    assertEquals(1, index.entriesFor(ArrayList.class));
  }

  @Test
  void aClassWithTheSameNameFromAnotherLoaderIsNotMatched() throws Exception {
    WeakClassIndex index = new WeakClassIndex(4);
    index.add(Fixture.class);

    assertFalse(index.contains(IsolatingLoader.defineAgain(Fixture.class)));
  }

  @Test
  void refusesNewClassesAtTheLimit() {
    WeakClassIndex index = new WeakClassIndex(2);
    int added = 0;
    for (Class<?> type : JDK_CLASSES) {
      if (index.add(type)) {
        added++;
      }
    }

    assertEquals(2, added);
    assertTrue(index.contains(JDK_CLASSES[0]));
    assertTrue(index.contains(JDK_CLASSES[1]));
  }

  @Test
  void doesNotKeepClassLoadersAliveAndReusesTheirRoom() throws Exception {
    WeakClassIndex index = new WeakClassIndex(2);
    List<WeakReference<ClassLoader>> loaders = addThrowawayCopies(index, 2);
    awaitCollected(loaders);

    // the limit is reached, but both taken slots belong to unloaded classes
    assertTrue(index.add(ArrayList.class));
    assertTrue(index.add(HashSet.class));
    assertTrue(index.contains(ArrayList.class));
    assertTrue(index.contains(HashSet.class));
  }

  @Test
  void aClassAfterAClearedSlotIsNotAddedTwice() throws Exception {
    WeakClassIndex index = new WeakClassIndex(4);
    // a copy shares Fixture's name and so its hash, so Fixture lands after the copy's slot
    List<WeakReference<ClassLoader>> loaders = addThrowawayCopies(index, 1);
    assertTrue(index.add(Fixture.class));
    awaitCollected(loaders);

    assertTrue(index.add(Fixture.class));
    assertEquals(1, index.entriesFor(Fixture.class));
  }

  @Test
  void concurrentAddsAreAllFound() throws Exception {
    WeakClassIndex index = new WeakClassIndex(16);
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
              for (int i = 0; i < JDK_CLASSES.length; i++) {
                index.add(JDK_CLASSES[(i + offset) % JDK_CLASSES.length]);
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
    for (Class<?> type : JDK_CLASSES) {
      assertTrue(index.contains(type));
    }
  }

  /** Adds {@code count} copies of Fixture, each from its own loader, keeping no strong refs. */
  private static List<WeakReference<ClassLoader>> addThrowawayCopies(
      WeakClassIndex index, int count) throws Exception {
    List<WeakReference<ClassLoader>> loaders = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      Class<?> copy = IsolatingLoader.defineAgain(Fixture.class);
      assertTrue(index.add(copy));
      loaders.add(new WeakReference<>(copy.getClassLoader()));
    }
    return loaders;
  }

  private static void awaitCollected(List<WeakReference<ClassLoader>> loaders)
      throws InterruptedException {
    for (int i = 0; i < 50 && !allCollected(loaders); i++) {
      System.gc();
      Thread.sleep(20);
    }
    for (WeakReference<ClassLoader> loader : loaders) {
      assertNull(loader.get(), "the index kept a class, and so its loader, alive");
    }
  }

  private static boolean allCollected(List<WeakReference<ClassLoader>> loaders) {
    for (WeakReference<ClassLoader> loader : loaders) {
      if (loader.get() != null) {
        return false;
      }
    }
    return true;
  }
}
