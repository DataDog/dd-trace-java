package com.datadog.profiling.controller;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A one-shot signal that is completed once, and awaited with a deadline. Used instead of {@link
 * java.util.concurrent.CompletableFuture}, whose class initialization starts the common {@code
 * ForkJoinPool}, which is costly in {@code premain} and triggers the fork/join instrumentation.
 */
final class Completion {
  private static final Logger log = LoggerFactory.getLogger(Completion.class);
  private volatile boolean done;
  // guarded by this
  private List<Runnable> callbacks;

  boolean isDone() {
    return done;
  }

  void complete() {
    final List<Runnable> toRun;
    synchronized (this) {
      if (done) {
        return;
      }
      done = true;
      toRun = callbacks;
      callbacks = null;
      notifyAll();
    }
    if (toRun != null) {
      for (final Runnable callback : toRun) {
        runCallback(callback);
      }
    }
  }

  /**
   * Runs the callback on the thread that completes this, or on this one if already complete.
   */
  void whenComplete(final Runnable callback) {
    synchronized (this) {
      if (!done) {
        if (callbacks == null) {
          callbacks = new ArrayList<>(1);
        }
        callbacks.add(callback);
        return;
      }
    }
    runCallback(callback);
  }

  private synchronized void removeCallback(final Runnable callback) {
    if (callbacks != null) {
      callbacks.remove(callback);
    }
  }

  /**
   * Isolates a failing callback, like {@code CompletableFuture} does: it must neither skip the
   * other callbacks nor fail the thread that completes this, e.g. one stopping a recording. Logged
   * at warn, since a lost callback can be a restart that never happens, and a failure to log it is
   * ignored.
   */
  private static void runCallback(final Runnable callback) {
    try {
      callback.run();
    } catch (final Throwable t) {
      try {
        log.warn("Profiling completion callback failed", t);
      } catch (final Throwable ignored) {
        // logging can fail too, e.g. under heap pressure: keep it from skipping the other callbacks
      }
    }
  }

  /**
   * Wakes the waiters so that they check their {@code ends} again. The state they check is the
   * completion of {@code ends}, set before this runs, not a field of this: the monitor is only
   * taken so that a wake can't slip between a waiter's check and its wait.
   */
  @SuppressFBWarnings(
      value = "NN_NAKED_NOTIFY",
      justification = "the notified state is ends.done, which is set before the callback runs"
  )
  private synchronized void wake() {
    notifyAll();
  }

  /**
   * Waits until this is complete or the deadline (in {@link System#nanoTime()}) is over, or, if
   * {@code ends} isn't null, until it is complete.
   *
   * @return whether this completed
   */
  boolean await(final long deadline, final Completion ends) {
    // registered before checking it under the monitor that the wake takes, so it can't be missed
    final Runnable wake = ends == null ? null : this::wake;
    if (wake != null) {
      ends.whenComplete(wake);
    }
    try {
      synchronized (this) {
        while (!done && (ends == null || !ends.isDone())) {
          final long remaining = deadline - System.nanoTime();
          if (remaining <= 0) {
            break;
          }
          TimeUnit.NANOSECONDS.timedWait(this, remaining);
        }
        return done;
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return done;
    } finally {
      if (wake != null) {
        ends.removeCallback(wake);
      }
    }
  }
}
