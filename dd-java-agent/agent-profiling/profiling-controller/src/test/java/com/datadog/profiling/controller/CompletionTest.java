package com.datadog.profiling.controller;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class CompletionTest {

  private static long deadlineIn(long millis) {
    return System.nanoTime() + MILLISECONDS.toNanos(millis);
  }

  private static Runnable failing() {
    return () -> {
      throw new IllegalStateException("callback failure");
    };
  }

  @Test
  void completeTwiceRunsCallbacksOnce() {
    final Completion completion = new Completion();
    final List<String> ran = new ArrayList<>();
    completion.whenComplete(() -> ran.add("a"));

    completion.complete();
    completion.complete();

    assertTrue(completion.isDone());
    assertEquals(Collections.singletonList("a"), ran);
  }

  @Test
  void callbackRegisteredAfterCompletionRunsRightAway() {
    final Completion completion = new Completion();
    completion.complete();
    final AtomicBoolean ran = new AtomicBoolean();

    completion.whenComplete(() -> ran.set(true));

    assertTrue(ran.get());
  }

  @Test
  void failingCallbackDoesNotSkipOthersNorFailCompletion() {
    final Completion completion = new Completion();
    final List<String> ran = new ArrayList<>();
    completion.whenComplete(() -> ran.add("first"));
    completion.whenComplete(failing());
    completion.whenComplete(() -> ran.add("last"));

    completion.complete();

    assertEquals(Arrays.asList("first", "last"), ran);
  }

  @Test
  void failingCallbackRegisteredAfterCompletionIsIsolated() {
    final Completion completion = new Completion();
    completion.complete();

    assertDoesNotThrow(() -> completion.whenComplete(failing()));
  }

  @Test
  void awaitTimesOutWhenNotCompleted() {
    assertFalse(new Completion().await(deadlineIn(20), null));
  }

  @Test
  void awaitReturnsOnceCompleted() throws Exception {
    final Completion completion = new Completion();
    final AtomicBoolean result = new AtomicBoolean();
    final Thread waiter =
        new Thread(() -> result.set(completion.await(deadlineIn(10_000), null)), "waiter");
    waiter.start();

    completion.complete();
    waiter.join(SECONDS.toMillis(5));

    assertFalse(waiter.isAlive());
    assertTrue(result.get());
  }

  @Test
  void awaitEndsEarlyOnceEndsIsCompleted() throws Exception {
    final Completion completion = new Completion();
    final Completion ends = new Completion();
    final AtomicBoolean result = new AtomicBoolean(true);
    final Thread waiter =
        new Thread(() -> result.set(completion.await(deadlineIn(60_000), ends)), "waiter");
    final long start = System.nanoTime();
    waiter.start();

    ends.complete();
    waiter.join(SECONDS.toMillis(5));

    assertFalse(waiter.isAlive(), "the wait must end long before its deadline");
    assertFalse(result.get(), "ends completing doesn't complete the awaited one");
    assertTrue(System.nanoTime() - start < SECONDS.toNanos(30));
  }

  @Test
  void awaitReturnsRightAwayWhenEndsAlreadyCompleted() {
    final Completion ends = new Completion();
    ends.complete();

    assertFalse(new Completion().await(deadlineIn(60_000), ends));
  }

  @Test
  void awaitDoesNotLeaveItsWakeupOnEnds() {
    final Completion ends = new Completion();
    final List<String> ran = new ArrayList<>();
    ends.whenComplete(() -> ran.add("other"));

    assertFalse(new Completion().await(deadlineIn(10), ends));
    ends.complete();

    assertEquals(Collections.singletonList("other"), ran);
  }

  @Test
  void interruptedAwaitKeepsTheInterruptFlag() throws Exception {
    final Completion completion = new Completion();
    final AtomicBoolean result = new AtomicBoolean(true);
    final AtomicBoolean interrupted = new AtomicBoolean();
    final CountDownLatch finished = new CountDownLatch(1);
    final Thread waiter =
        new Thread(
            () -> {
              result.set(completion.await(deadlineIn(60_000), null));
              interrupted.set(Thread.currentThread().isInterrupted());
              finished.countDown();
            },
            "waiter");
    waiter.start();

    waiter.interrupt();

    assertTrue(finished.await(5, SECONDS));
    assertFalse(result.get());
    assertTrue(interrupted.get());
  }
}
