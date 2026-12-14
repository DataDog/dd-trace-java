package com.datadog.iast.overhead;

import static com.datadog.iast.model.VulnerabilityType.SQL_INJECTION;
import static com.datadog.iast.model.VulnerabilityType.WEAK_CIPHER;
import static com.datadog.iast.model.VulnerabilityType.WEAK_HASH;
import static com.datadog.iast.overhead.OverheadContext.GLOBAL_MAP_MAX_SIZE;
import static com.datadog.iast.overhead.OverheadContext.globalMap;
import static com.datadog.iast.overhead.OverheadTestHelper.newCopy;
import static com.datadog.iast.overhead.OverheadTestHelper.newCounters;
import static datadog.trace.api.iast.IastDetectionMode.UNLIMITED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import com.datadog.iast.overhead.OverheadController.OverheadControllerImpl;
import datadog.trace.api.Config;
import datadog.trace.api.iast.IastContext;
import datadog.trace.test.util.DDJavaSpecification;
import datadog.trace.util.AgentTaskScheduler;
import java.util.concurrent.atomic.AtomicIntegerArray;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class OverheadContextTest extends DDJavaSpecification {

  // globalMap is static: other test classes running in the same JVM may leave entries behind
  @BeforeEach
  @AfterEach
  void cleanup() {
    globalMap.clear();
  }

  @Test
  void canResetGlobalOverheadContext() {
    // given:
    AgentTaskScheduler taskScheduler = mock(AgentTaskScheduler.class);
    Config config = Config.get();
    boolean globalFallback = config.getIastContextMode() == IastContext.Mode.GLOBAL;
    OverheadControllerImpl overheadController =
        new OverheadControllerImpl(
            config.getIastRequestSampling(),
            config.getIastMaxConcurrentRequests(),
            globalFallback,
            taskScheduler);

    // when:
    overheadController.globalContext.consumeQuota(1);

    // then:
    assertEquals(1, overheadController.globalContext.getAvailableQuota());

    // when:
    overheadController.globalContext.reset();

    // then:
    assertEquals(2, overheadController.globalContext.getAvailableQuota());
  }

  @Test
  void quotaIsNotConsumedOnceItHasBeenExhausted() {
    // given:
    Config config = Config.get();
    OverheadContext overheadContext =
        new OverheadContext(config.getIastVulnerabilitiesPerRequest());

    // when: reduce quota by two
    boolean consumed = overheadContext.consumeQuota(2);

    // then: available quota is zero
    assertTrue(consumed);
    assertEquals(0, overheadContext.getAvailableQuota());

    // when: reduce quota again
    consumed = overheadContext.consumeQuota(1);

    // then: available quota still zero
    assertFalse(consumed);
    assertEquals(0, overheadContext.getAvailableQuota());
  }

  @Test
  void unlimitedQuota() {
    // given:
    OverheadContext overheadContext = new OverheadContext(UNLIMITED);

    // when:
    int notConsumed = 0;
    for (int index = 0; index < 1_000_000; index++) {
      if (!overheadContext.consumeQuota(1)) {
        notConsumed++;
      }
    }

    // then:
    assertEquals(0, notConsumed);
    assertEquals(Integer.MAX_VALUE, overheadContext.getAvailableQuota());
  }

  @Test
  void ifItIsGlobalSamplingMapsAreNull() {
    // given:
    OverheadContext ctx = new OverheadContext(1, true);

    // expect:
    assertNull(ctx.getRequestMap());
    assertNull(ctx.getCopyMap());
  }

  @Test
  void resetMapsIsNoOpWhenContextIsGlobal() {
    // given:
    OverheadContext ctx = new OverheadContext(5, true);
    AtomicIntegerArray array = newCounters();
    array.incrementAndGet(WEAK_HASH.type());
    globalMap.put("endpoint", array);

    // when:
    ctx.resetMaps();

    // then:
    // globalMap remains unchanged
    assertEquals(1, globalMap.get("endpoint").get(WEAK_HASH.type()));
    assertNull(ctx.getCopyMap());
    assertNull(ctx.getRequestMap());
  }

  @Test
  void resetMapsClearsRequestAndCopyMapsWhenQuotaRemains() {
    // given:
    OverheadContext ctx = new OverheadContext(3, false);
    // Prepare global entry for "endpoint"
    AtomicIntegerArray globalArray = newCounters();
    globalArray.getAndSet(SQL_INJECTION.type(), 2);
    globalMap.put("endpoint", globalArray);
    AtomicIntegerArray requestArray = newCounters();
    requestArray.set(WEAK_HASH.type(), 1);
    ctx.getRequestMap().put("endpoint", requestArray);
    int[] copyArray = newCopy();
    copyArray[WEAK_HASH.type()] = 1;
    ctx.getCopyMap().put("endpoint", copyArray);
    assertTrue(ctx.getAvailableQuota() > 0);

    // when:
    ctx.resetMaps();

    // then:
    // Since quota > 0, we remove any global entry for "endpoint" (none here)
    assertTrue(globalMap.isEmpty());
  }

  @Test
  void resetMapsMergesAndUpdatesGlobalEntryWhenQuotaConsumed() {
    // given:
    OverheadContext ctx = new OverheadContext(1, false);
    AtomicIntegerArray globalArray = newCounters();
    globalArray.getAndSet(WEAK_HASH.type(), 1);
    globalMap.put("endpoint", globalArray);
    // Simulate we saw 3 in this request
    AtomicIntegerArray requestArray = newCounters();
    requestArray.set(WEAK_HASH.type(), 3);
    ctx.getRequestMap().put("endpoint", requestArray);
    int[] copyArray = newCopy();
    copyArray[WEAK_HASH.type()] = 1;
    ctx.getCopyMap().put("endpoint", copyArray);
    ctx.consumeQuota(1);
    assertEquals(0, ctx.getAvailableQuota());

    // when:
    ctx.resetMaps();

    // then:
    // The max of (global=1, request=3) is 3, so globalMap is updated
    assertEquals(3, globalMap.get("endpoint").get(WEAK_HASH.type()));
  }

  @Test
  void
      resetMapsMergesAndUpdatesGlobalEntryWhenQuotaConsumedAndCounterLowerOrEqualToGlobalCounter() {
    // given:
    OverheadContext ctx = new OverheadContext(1, false);
    AtomicIntegerArray globalArray = newCounters();
    globalArray.getAndSet(WEAK_HASH.type(), 2);
    globalMap.put("endpoint", globalArray);
    AtomicIntegerArray requestArray = newCounters();
    requestArray.set(WEAK_HASH.type(), 1);
    ctx.getRequestMap().put("endpoint", requestArray);
    int[] copyArray = newCopy();
    copyArray[WEAK_HASH.type()] = 2;
    ctx.getCopyMap().put("endpoint", copyArray);
    ctx.consumeQuota(1);
    assertEquals(0, ctx.getAvailableQuota());

    // when:
    ctx.resetMaps();

    // then:
    // The max of (global=1, request=3) is 3, so globalMap is updated
    assertEquals(2, globalMap.get("endpoint").get(WEAK_HASH.type()));
  }

  @Test
  void resetMapsMergesAndUpdatesGlobalEntryWhenQuotaConsumedAndAVulnIsDetectedInANewEndpoint() {
    // given:
    OverheadContext ctx = new OverheadContext(1, false);
    AtomicIntegerArray globalArray = newCounters();
    globalArray.getAndSet(WEAK_HASH.type(), 1);
    globalMap.put("endpoint", globalArray);
    AtomicIntegerArray requestArray = newCounters();
    requestArray.set(WEAK_CIPHER.type(), 1);
    ctx.getRequestMap().put("endpoint2", requestArray);
    int[] copyArray = newCopy();
    copyArray[WEAK_HASH.type()] = 1;
    ctx.getCopyMap().put("endpoint", copyArray);
    ctx.consumeQuota(1);
    assertEquals(0, ctx.getAvailableQuota());

    // when:
    ctx.resetMaps();

    // then:
    assertEquals(1, globalMap.get("endpoint").get(WEAK_HASH.type()));
    assertEquals(1, globalMap.get("endpoint2").get(WEAK_CIPHER.type()));
  }

  @Test
  void computeIfAbsentShouldNotClearUntilSizeExceedsGlobalMapMaxSize() {
    // given: We know the maximum size
    int maxSize = GLOBAL_MAP_MAX_SIZE;

    // when: We insert exactly maxSize distinct keys via computeIfAbsent
    for (int index = 1; index <= maxSize; index++) {
      int value = index;
      AtomicIntegerArray arr =
          globalMap.computeIfAbsent(
              "key" + index, key -> new AtomicIntegerArray(new int[] {value}));
      // verify returned array holds the correct value
      assertEquals(index, arr.get(0));
    }

    // then: The map size is exactly maxSize and none of those keys was evicted
    assertEquals(maxSize, globalMap.size());
    for (int index = 1; index <= maxSize; index++) {
      assertTrue(globalMap.containsKey("key" + index));
      assertEquals(index, globalMap.get("key" + index).get(0));
    }

    // when: We invoke computeIfAbsent on one more distinct key, which should trigger clear()
    AtomicIntegerArray extra =
        globalMap.computeIfAbsent("keyExtra", key -> new AtomicIntegerArray(new int[] {999}));

    // then:
    assertEquals(1, globalMap.size());
    // And the returned array is still the one newly created
    assertEquals(999, extra.get(0));
  }
}
