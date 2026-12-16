package datadog.trace.core.scopemanager;

import static datadog.trace.api.config.TracerConfig.SCOPE_DEPTH_LIMIT;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.Context;
import datadog.context.ContextKey;
import datadog.context.ContextScope;
import datadog.trace.api.Config;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/** Exercises concurrent first installation without enabling test replacement. */
class ContextManagerInstallationRaceForkedTest {
  @Test
  void concurrentInstallationsShareOneManager() throws Exception {
    Properties properties = new Properties();
    properties.setProperty(SCOPE_DEPTH_LIMIT, "1");
    Config firstConfig = Config.get(properties);
    properties.setProperty(SCOPE_DEPTH_LIMIT, "3");
    Config secondConfig = Config.get(properties);
    ExecutorService workers = Executors.newFixedThreadPool(2);
    CountDownLatch start = new CountDownLatch(1);
    try {
      Future<ContinuableScopeManager> first =
          workers.submit(() -> installAfter(start, firstConfig));
      Future<ContinuableScopeManager> second =
          workers.submit(() -> installAfter(start, secondConfig));
      start.countDown();

      ContinuableScopeManager selected = first.get(10, SECONDS);
      assertSame(selected, second.get(10, SECONDS));
      assertSame(selected, ContextManagerInstaller.legacyScopeManager());
      Context context = Context.root().with(ContextKey.named("concurrent-installation"), "value");
      try (ContextScope ignored = selected.attach(context)) {
        assertSame(context, Context.current());
      }
      assertSame(Context.root(), Context.current());
    } finally {
      workers.shutdownNow();
      assertTrue(workers.awaitTermination(10, SECONDS));
    }
  }

  private static ContinuableScopeManager installAfter(CountDownLatch start, Config config)
      throws InterruptedException {
    start.await();
    ContextManagerInstaller.install(config);
    return ContextManagerInstaller.legacyScopeManager();
  }
}
