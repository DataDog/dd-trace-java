package com.datadog.iast.taint;

import static datadog.trace.api.config.IastConfig.IAST_TELEMETRY_VERBOSITY;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import com.datadog.iast.model.Range;
import datadog.trace.api.iast.telemetry.IastMetric;
import datadog.trace.api.iast.telemetry.IastMetricCollector;
import datadog.trace.api.iast.telemetry.IastMetricCollector.IastMetricData;
import datadog.trace.api.iast.telemetry.Verbosity;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import datadog.trace.test.util.CircularBuffer;
import datadog.trace.test.util.DDJavaSpecification;
import datadog.trace.util.AgentTaskScheduler;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class TaintedMapTest extends DDJavaSpecification {
  private static final Range[] NO_RANGES = new Range[0];
  private Logger logger;
  private Level defaultLevel;

  @BeforeEach
  void setup() {
    logger = (Logger) TaintedMap.Debug.LOGGER;
    defaultLevel = logger.getLevel();
  }

  @AfterEach
  void cleanup() {
    logger.setLevel(defaultLevel);
  }

  @Test
  void simpleWorkflow() {
    // given
    TaintedMap map = new TaintedMap.TaintedMapImpl();
    Object object = new Object();
    TaintedObject tainted = new TaintedObject(object, NO_RANGES);
    // expect
    assertEquals(0, size(map));
    assertEquals(0, map.count());
    // when
    map.put(tainted);
    // then
    assertEquals(1, size(map));
    assertEquals(1, map.count());
    // and
    assertNotNull(map.get(object));
    assertSame(object, map.get(object).get());
    // when
    map.clear();
    // then
    assertEquals(0, size(map));
    assertEquals(0, map.count());
  }

  @Test
  void getNonExistentObject() {
    // given
    TaintedMap map = new TaintedMap.TaintedMapImpl();
    Object object = new Object();
    // expect
    assertNull(map.get(object));
    assertEquals(0, size(map));
    assertEquals(0, map.count());
  }

  @Test
  void putDeduplicatesTheLastElementOfABucket() {
    // given
    // capacity 1 forces every entry into the same bucket chain
    TaintedMap map = new TaintedMap.TaintedMapImpl(1);
    Object first = new Object();
    Object second = new Object();
    Object third = new Object();
    map.put(new TaintedObject(first, NO_RANGES));
    map.put(new TaintedObject(second, NO_RANGES));
    TaintedObject originalThird = new TaintedObject(third, NO_RANGES);
    map.put(originalThird);
    // when
    map.put(new TaintedObject(third, NO_RANGES));
    // then
    assertEquals(3, map.count());
    assertSame(originalThird, map.get(third));
  }

  @Test
  void lastPutAlwaysExists() {
    // given
    int capacity = 256;
    TaintedMap map = new TaintedMap.TaintedMapImpl();
    int nTotalObjects = capacity * 10;
    // expect
    for (int index = 0; index < nTotalObjects; index++) {
      Object object = new Object();
      TaintedObject tainted = new TaintedObject(object, NO_RANGES);
      map.put(tainted);
      assertSame(tainted, map.get(object));
    }
  }

  @Test
  void garbageCollectedEntriesArePurged() {
    // given
    int capacity = 128;
    int flatModeThreshold = 64;
    TaintedMap map = new TaintedMap.TaintedMapImpl(capacity);

    int iters = 16;
    int nObjectsPerIter = flatModeThreshold - 1;
    AtomicInteger atomic = new AtomicInteger();
    ObjectGen gen = new ObjectGen(capacity, () -> "object_" + atomic.incrementAndGet());
    CircularBuffer<Object> objectBuffer = new CircularBuffer<>(iters);
    // when
    for (int iter = 0; iter < iters; iter++) {
      List<TaintedObject> queue = new ArrayList<>();
      for (Object object : gen.genObjects(nObjectsPerIter, ObjectGen.TRUE)) {
        TaintedObject tainted = new TaintedObject(object, NO_RANGES);
        map.put(tainted);
        queue.add(tainted);
      }
      // Clear previous objects
      for (TaintedObject tainted : queue) {
        Object referent = tainted.get();
        tainted.clear();
        map.get(referent);
      }
      queue.clear();
      // Trigger purge
      Object object = gen.genObjects(1, ObjectGen.TRUE).get(0);
      TaintedObject tainted = new TaintedObject(object, NO_RANGES);
      objectBuffer.add(object);
      map.put(tainted);
    }
    // then
    List<TaintedObject> entries = toList(map);
    assertEquals(iters, size(map), entries::toString);
    assertEquals(iters, map.count());
    long liveEntries = entries
      .stream()
      .filter(entry -> entry.get() != null)
      .count();
    assertEquals(iters, liveEntries);
    // and: all objects are as expected
    for (Object object : objectBuffer) {
      TaintedObject tainted = map.get(object);
      assertNotNull(tainted);
      assertSame(object, tainted.get());
    }
  }

  @Test
  void multiThreadedWithNoCollisionsNoGc() throws Exception {
    // given
    int capacity = 128;
    int nThreads = 16;
    int nObjectsPerThread = 1000;
    TaintedMap map = new TaintedMap.TaintedMapImpl(capacity, nObjectsPerThread, 1, TimeUnit.HOURS);
    // and
    ObjectGen gen = new ObjectGen(capacity);
    ExecutorService executorService = Executors.newFixedThreadPool(nThreads);
    try {
      CountDownLatch latch = new CountDownLatch(nThreads);
      List<List<Object>> buckets = gen.genBuckets(nThreads, nObjectsPerThread, ObjectGen.TRUE);
      // when: puts from different threads to different buckets
      List<Future<?>> futures = new ArrayList<>();
      for (List<Object> bucket : buckets) {
        futures.add(executorService.submit(() -> {
          latch.countDown();
          latch.await();
          for (Object object : bucket) {
            map.put(new TaintedObject(object, NO_RANGES));
          }
          return null;
        }));
      }
      for (Future<?> future : futures) {
        future.get();
      }
      // then
      assertEquals(nThreads, buckets.size());
      // and: all objects are as expected
      for (List<Object> bucket : buckets) {
        for (Object object : bucket) {
          assertNotNull(map.get(object));
          assertSame(object, map.get(object).get());
        }
      }
    } finally {
      executorService.shutdown();
    }
  }

  @Test
  void clearIsThreadSafe() throws Exception {
    // given
    int capacity = 128;
    int nObjectsPerThread = 32;
    TaintedMap map = new TaintedMap.TaintedMapImpl(capacity, nObjectsPerThread, 1, TimeUnit.HOURS);
    // and
    int nThreads = 16;
    ObjectGen gen = new ObjectGen(capacity);
    ExecutorService executorService = Executors.newFixedThreadPool(nThreads);
    try {
      CountDownLatch latch = new CountDownLatch(nThreads);
      // when: puts from different threads to any buckets
      List<Future<?>> futures = new ArrayList<>();
      for (int thread = 0; thread < nThreads; thread++) {
        // Each thread has multiple objects for each bucket
        List<TaintedObject> taintedObjects = new ArrayList<>();
        for (List<Object> bucket : gen.genBuckets(capacity, nObjectsPerThread)) {
          for (Object object : bucket) {
            taintedObjects.add(new TaintedObject(object, NO_RANGES));
          }
        }
        Collections.shuffle(taintedObjects);

        futures.add(executorService.submit(() -> {
          latch.countDown();
          latch.await();
          for (TaintedObject tainted : taintedObjects) {
            if (System.identityHashCode(tainted) % 10 == 0) {
              map.clear();
            }
            map.put(tainted);
          }
          return null;
        }));
      }
      for (Future<?> future : futures) {
        future.get();
      }
      map.clear();
      // then
      assertEquals(0, size(map));
      assertEquals(0, map.count());
    } finally {
      executorService.shutdown();
    }
  }

  @Test
  void mapPurgesElementsOnPutGet() {
    // given
    // single bucket
    int capacity = 1;
    TaintedMap map = new TaintedMap.TaintedMapImpl(capacity);
    ObjectGen gen = new ObjectGen(capacity);
    List<TaintedObject> tainted = new ArrayList<>();
    for (Object object : gen.genObjects(5, ObjectGen.TRUE)) {
      tainted.add(new TaintedObject(object, NO_RANGES));
    }
    // when: purging the head with put
    map.put(tainted.get(0));
    tainted.get(0).clear();
    map.put(tainted.get(1));
    // then
    assertEquals(1, size(map));
    assertEquals(1, map.count());
    // when: purging an element in the middle with put
    map.put(tainted.get(2));
    map.put(tainted.get(3));
    tainted.get(2).clear();
    map.put(tainted.get(4));
    // then
    assertEquals(3, size(map));
    assertEquals(3, map.count());
    // when: purging the tail with get
    tainted.get(4).clear();
    map.get("I am not in the map!!!");
    // then
    assertEquals(2, size(map));
    assertEquals(2, map.count());
  }

  @Test
  void noOpImplementation() {
    // setup
    TaintedMap instance = TaintedMap.NoOp.INSTANCE;
    String toTaint = "test";
    // when
    // put returns void, the Spock `tainted == null` check was always true
    instance.put(new TaintedObject(toTaint, NO_RANGES));
    // then
    assertNull(instance.get(toTaint));
    assertEquals(0, instance.count());
    assertEquals(0, size(instance));
    assertFalse(instance.iterator().hasNext());
  }

  @Test
  void debugInstance() {
    // setup
    TaintedMap map = new TaintedMap.Debug(
        new TaintedMap.TaintedMapImpl(
            TaintedMap.DEFAULT_CAPACITY,
            Integer.MAX_VALUE,
            1,
            TimeUnit.HOURS
        )
    );
    int capacity = TaintedMap.Debug.COMPUTE_STATISTICS_INTERVAL;
    ObjectGen gen = new ObjectGen(capacity);
    logger.setLevel(Level.ALL);
    // when
    assertDoesNotThrow(() -> {
      for (Object object : gen.genObjects(capacity, ObjectGen.TRUE)) {
        map.put(new TaintedObject(object, NO_RANGES));
      }
    });
    // then
    assertEquals(capacity, size(map));
  }

  @Test
  void maxAgeOfEntries() {
    // setup
    int maxAge = 0;
    TimeUnit maxAgeUnit = TimeUnit.MILLISECONDS;
    MockAgentTaskScheduler purge = new MockAgentTaskScheduler();
    TaintedMap map = new TaintedMap.TaintedMapImpl(
        4,
        TaintedMap.DEFAULT_MAX_BUCKET_SIZE,
        maxAge,
        maxAgeUnit,
        purge
    );
    List<String> items = new ArrayList<>();
    for (int index = 0; index <= 10; index++) {
      items.add(String.valueOf(index));
    }
    for (String item : items) {
      map.put(new TaintedObject(item, NO_RANGES));
    }
    // when: first purge is called
    purge.triggerAll();
    // then: all the items remain in the map and the generation changes
    assertEquals(items.size(), map.count());
    // when: second purge is called
    purge.triggerAll();
    // then: the items are removed from the map as they belong to the previous generation
    assertEquals(0, map.count());
  }

  @TableTest({
    "scenario    | verbosity  ",
    "debug       | DEBUG      ",
    "information | INFORMATION",
    "mandatory   | MANDATORY  ",
    "off         | OFF        "
  })
  void flatMode(Verbosity verbosity) {
    // given
    WithConfigExtension.injectSysConfig(IAST_TELEMETRY_VERBOSITY, verbosity.name());
    // and
    // the global collector is a no-op until IastSystem starts, register a real one
    IastMetricCollector previousCollector = IastMetricCollector.get();
    IastMetricCollector collector = new IastMetricCollector();
    IastMetricCollector.register(collector);
    try {
      // and
      // single bucket and only one entry per bucket
      TaintedMap map = new TaintedMap.TaintedMapImpl(1, 1, 1, TimeUnit.HOURS);
      // when
      map.put(new TaintedObject("test1", NO_RANGES));
      // then
      assertEquals(1, map.count());
      assertEquals("test1", map.iterator().next().get());
      assertTrue(fetchMetrics(collector).isEmpty());
      // when
      map.put(new TaintedObject("test2", NO_RANGES));
      // then
      assertEquals(1, map.count());
      assertEquals("test2", map.iterator().next().get());
      Collection<IastMetricData> metrics = fetchMetrics(collector);
      if (IastMetric.TAINTED_FLAT_MODE.isEnabled(verbosity)) {
        assertTrue(
            metrics
              .stream()
              .anyMatch(data -> data.getMetric() == IastMetric.TAINTED_FLAT_MODE),
            metrics::toString
        );
      } else {
        assertTrue(metrics.isEmpty(), metrics::toString);
      }
    } finally {
      IastMetricCollector.register(previousCollector);
    }
  }

  private static Collection<IastMetricData> fetchMetrics(IastMetricCollector collector) {
    collector.prepareMetrics();
    return collector.drain();
  }

  /**
   * Number of entries returned by the map iterator (Groovy {@code Iterable.size()}).
   */
  private static int size(TaintedMap map) {
    return toList(map).size();
  }

  private static List<TaintedObject> toList(TaintedMap map) {
    List<TaintedObject> entries = new ArrayList<>();
    for (TaintedObject entry : map) {
      entries.add(entry);
    }
    return entries;
  }

  private static class MockAgentTaskScheduler extends AgentTaskScheduler {
    private final Map<Object, Task<?>> tasks = new WeakHashMap<>();

    MockAgentTaskScheduler() {
      super(null);
    }

    @SuppressWarnings("unchecked")
    void triggerAll() {
      for (Map.Entry<Object, Task<?>> entry : new ArrayList<>(tasks.entrySet())) {
        ((Task<Object>) entry.getValue()).run(entry.getKey());
      }
    }

    @Override
    public <T> void weakScheduleAtFixedRate(
        Task<T> task,
        T target,
        long initialDelay,
        long period,
        TimeUnit unit
    ) {
      tasks.put(target, task);
    }
  }
}
