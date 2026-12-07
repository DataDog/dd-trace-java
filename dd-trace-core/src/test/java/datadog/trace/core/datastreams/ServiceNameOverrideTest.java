package datadog.trace.core.datastreams;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import datadog.context.ContextScope;
import datadog.trace.api.datastreams.DataStreamsServiceName;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class ServiceNameOverrideTest {
  private static final long TIMEOUT_SECONDS = 10;

  @Test
  void readsNullBeforeAnyNameIsSet() {
    assertNull(new ServiceNameOverride().get());
  }

  @Test
  void threadsCreatedWhileSetInheritTheName() throws InterruptedException {
    ServiceNameOverride override = new ServiceNameOverride();
    override.set("connector");
    try {
      assertEquals("connector", readFromNewThread(override));
    } finally {
      override.remove();
    }

    assertNull(readFromNewThread(override));
  }

  @Test
  void executorWorkerThreadsDoNotInheritTheName() throws Exception {
    ServiceNameOverride override = new ServiceNameOverride();
    override.set("connector");
    // The pool's thread is created by this first submit, from this named thread
    ExecutorService pool = Executors.newSingleThreadExecutor();
    ForkJoinPool forkJoinPool = new ForkJoinPool(1);
    try {
      assertNull(pool.submit(override::get).get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
      assertNull(forkJoinPool.submit(override::get).get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    } finally {
      pool.shutdownNow();
      forkJoinPool.shutdownNow();
      override.remove();
    }
  }

  @Test
  void threadsATaskStartsOnAPoolThreadInheritTheName() throws Exception {
    ServiceNameOverride override = new ServiceNameOverride();
    // Like a Kafka Connect task, which runs on a pool thread and names it for the run
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      String seen =
          pool.submit(
                  () -> {
                    override.set("connector");
                    try {
                      return readFromNewThread(override);
                    } finally {
                      override.remove();
                    }
                  })
              .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
      assertEquals("connector", seen);
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void aNameInTheContextWins() {
    ServiceNameOverride override = new ServiceNameOverride();
    override.set("thread");
    try {
      try (ContextScope ignored = DataStreamsServiceName.attach("context")) {
        assertEquals("context", override.get());
      }
      assertEquals("thread", override.get());
    } finally {
      override.remove();
    }
  }

  @Test
  void noNameInTheContextHidesTheThreadsName() {
    ServiceNameOverride override = new ServiceNameOverride();
    override.set("thread");
    try {
      try (ContextScope ignored = DataStreamsServiceName.attach(null)) {
        assertNull(override.get());
      }
      assertEquals("thread", override.get());
    } finally {
      override.remove();
    }
  }

  private static String readFromNewThread(ServiceNameOverride override)
      throws InterruptedException {
    AtomicReference<String> seen = new AtomicReference<>("unread");
    Thread child = new Thread(() -> seen.set(override.get()));
    child.start();
    child.join();
    return seen.get();
  }
}
