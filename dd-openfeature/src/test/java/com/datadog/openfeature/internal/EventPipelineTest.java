package com.datadog.openfeature.internal;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

class EventPipelineTest {
  @Test
  void awaitThreadPreservesTheCallersInterruptStatus() throws InterruptedException {
    final CompletableFuture<Void> releaseWorker = new CompletableFuture<>();
    final Thread worker = new Thread(releaseWorker::join);
    worker.start();
    try {
      Thread.currentThread().interrupt();

      EventPipeline.awaitThread(worker, System.nanoTime() + SECONDS.toNanos(5));

      assertTrue(Thread.currentThread().isInterrupted());
    } finally {
      Thread.interrupted();
      releaseWorker.complete(null);
      worker.join();
    }
  }
}
