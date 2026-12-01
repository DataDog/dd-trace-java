package datadog.trace.core.datastreams;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class ServiceNameOverrideTest {

  @Test
  void readsNullBeforeAnyOverrideIsSet() {
    assertNull(new ServiceNameOverride().get());
  }

  @Test
  void threadsCreatedWhileSetInheritTheOverride() throws InterruptedException {
    ServiceNameOverride override = new ServiceNameOverride();
    override.set("connector");
    try {
      assertEquals("connector", override.get());
      assertEquals("connector", readFromNewThread(override));
    } finally {
      override.remove();
    }

    assertNull(override.get());
    assertNull(readFromNewThread(override));
  }

  @Test
  void threadsCreatedBeforeTheSetReadNull() throws InterruptedException {
    ServiceNameOverride override = new ServiceNameOverride();
    CountDownLatch overrideSet = new CountDownLatch(1);
    AtomicReference<String> seen = new AtomicReference<>("unread");
    Thread other =
        new Thread(() -> {
          try {
            overrideSet.await();
            seen.set(override.get());
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        });
    other.start();
    override.set("connector");
    try {
      overrideSet.countDown();
      other.join();
    } finally {
      override.remove();
    }

    assertNull(seen.get());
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
