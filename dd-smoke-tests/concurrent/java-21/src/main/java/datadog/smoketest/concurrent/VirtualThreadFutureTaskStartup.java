package datadog.smoketest.concurrent;

import java.lang.reflect.Field;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Sleeps in a virtual thread before any other FutureTask use, then checks that FutureTask was
 * transformed when it loaded: it carries the field the agent injects for its context store. On JDK
 * 21 the sleep schedules its unpark through a ScheduledFutureTask, the first FutureTask load.
 */
public class VirtualThreadFutureTaskStartup {
  private static final String INJECTED_FIELD_PREFIX = "__datadogContext";

  public static void main(String[] args) throws Exception {
    Thread sleeper = Thread.startVirtualThread(VirtualThreadFutureTaskStartup::sleep);
    sleeper.join(10_000);
    if (sleeper.isAlive()) {
      throw new AssertionError("Virtual thread did not wake up");
    }
    try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
      if (executor.submit(() -> 7).get() != 7) {
        throw new AssertionError("Wrong result from the submitted callable");
      }
    }
    for (Field field : Class.forName("java.util.concurrent.FutureTask").getDeclaredFields()) {
      if (field.getName().startsWith(INJECTED_FIELD_PREFIX)) {
        return;
      }
    }
    throw new AssertionError("FutureTask was loaded without the agent's context store field");
  }

  private static void sleep() {
    try {
      Thread.sleep(20);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
