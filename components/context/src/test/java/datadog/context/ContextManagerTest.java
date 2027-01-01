package datadog.context;

import static datadog.context.Context.current;
import static datadog.context.Context.root;
import static datadog.context.ContextTest.STRING_KEY;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Phaser;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class ContextManagerTest extends ContextTestBase {
  @Test
  void testContextAttachment() {
    Context context1 = root().with(STRING_KEY, "value1");
    try (ContextScope scope1 = context1.attach()) {
      // Test context1 is attached
      assertSame(context1, current());
      assertSame(context1, scope1.context());
      Context context2 = context1.with(STRING_KEY, "value2");
      try (ContextScope scope2 = context2.attach()) {
        // Test context2 is attached
        assertSame(context2, current());
        assertSame(context2, scope2.context());
        // Can still access context1 from its scope
        assertSame(context1, scope1.context());
      }
      // Test context1 is restored
      assertSame(context1, current());
    }
  }

  @Test
  void testContextSwapping() {
    Context context1 = root().with(STRING_KEY, "value1");
    assertSame(root(), current());
    assertSame(root(), context1.swap());
    // Test context1 is attached
    Context context2 = context1.with(STRING_KEY, "value2");
    assertSame(context1, current());
    assertSame(context1, context2.swap());
    // Test context2 is attached
    assertSame(context2, current());
    assertSame(context2, root().swap());
    // Test we're now context-less
    assertSame(root(), current());
  }

  @Test
  void testNoopScopeContextReturnsAttachedContext() {
    Context context = root().with(STRING_KEY, "value");
    try (ContextScope outer = context.attach()) {
      // second attach returns a noop scope; verify context() reflects the attached context
      try (ContextScope noop = context.attach()) {
        assertSame(context, noop.context());
      }
    }
  }

  @Test
  void testNoopScopeReturnsCorrectContext() {
    Context context = root().with(STRING_KEY, "value");
    try (ContextScope outer = context.attach()) {
      try (ContextScope noop1 = context.attach();
          ContextScope noop2 = context.attach()) {
        assertSame(context, noop1.context());
        assertSame(context, noop2.context());
      }
    }
  }

  @Test
  void testNoopScopeCorrectContextAcrossManyContexts() {
    for (int i = 0; i < 200; i++) {
      Context ctx = root().with(STRING_KEY, "ctx-" + i);
      try (ContextScope outer = ctx.attach()) {
        try (ContextScope noop = ctx.attach()) {
          assertSame(ctx, noop.context());
        }
      }
    }
  }

  @Test
  void testAttachSameContextMultipleTimes() {
    Context context = root().with(STRING_KEY, "value1");
    try (ContextScope scope1 = context.attach()) {
      assertSame(context, current());
      // re-attaching an already-active context returns a noop scope
      try (ContextScope noop2 = context.attach()) {
        assertSame(context, noop2.context());
        try (ContextScope noop3 = context.attach()) {
          assertSame(context, noop3.context());
        }
        assertSame(context, current()); // noop close: context remains active
      }
      assertSame(context, current()); // still active after all noop closes
    }
    assertSame(root(), current()); // only the original scope deactivates on close
  }

  @Test
  void testOnlyCurrentScopeCanBeClosed() {
    Context context1 = root().with(STRING_KEY, "value1");
    try (ContextScope scope1 = context1.attach()) {
      Context context2 = context1.with(STRING_KEY, "value2");
      try (ContextScope ignored = context2.attach()) {
        // Try closing the non-current scope
        scope1.close();
        // Test context2 is still attached
        assertSame(context2, current());
      }
      // Test context1 is restored
      assertSame(context1, current());
    }
  }

  @Test
  void testClosingMultipleTimes() {
    Context context1 = root().with(STRING_KEY, "value1");
    try (ContextScope ignored = context1.attach()) {
      Context context2 = context1.with(STRING_KEY, "value2");
      try (ContextScope scope = context2.attach()) {
        // Test current context
        assertSame(context2, current());
        // Test current context deactivation
        scope.close();
        assertSame(context1, current());
        // Test multiple context deactivations don’t change current context
        scope.close();
        assertSame(context1, current());
      }
    }
  }

  @TableTest({
    "Scenario       | Resumed",
    "attached scope | false  ",
    "resumed scope  | true   "
  })
  void testClosingScopeOnDifferentThread(boolean resumed) throws Exception {
    Context previous = root().with(STRING_KEY, "previous");
    Context context = root().with(STRING_KEY, "migrated");
    Context unrelated = root().with(STRING_KEY, "unrelated");
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try (ContextScope ignored = previous.attach()) {
      try (ContextScope scope = resumed ? context.capture().resume() : context.attach()) {
        executor
            .submit(() -> {
              try {
                try (ContextScope workerScope = unrelated.attach()) {
                  // A foreign close must leave both threads' contexts intact.
                  scope.close();
                  assertSame(unrelated, current());
                }
                assertSame(root(), current());

                // Simulate restoring a coroutine's context on its new thread.
                context.swap();
                scope.close();
                assertSame(previous, current());

                // Migrated scope stays closed, even if its context is restored again.
                context.swap();
                scope.close();
                assertSame(context, current());
              } finally {
                root().swap();
              }
            })
            .get(10, TimeUnit.SECONDS);
        assertSame(context, current());
      } finally {
        // Restore previous context here; the original scope was closed on the worker thread
        previous.swap();
      }
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void testThreadIndependence() {
    /*
     * This test has 2 executors in addition to the main thread.
     * They are synchronized using a Phaser, and arrived before each assert phase.
     * If an assert fails in of one the executor, the executor is "deregister" to unblock the test,
     * and the exception is restored at the end of the test using "Future.get()".
     */
    ExecutorService executor = Executors.newFixedThreadPool(2);
    Phaser phaser = new Phaser(3);
    /*
     * Create first executor.
     */
    Future<?> future1 =
        executor.submit(() -> {
          try {
            // Fist step: check empty context
            phaser.arriveAndAwaitAdvance();
            assertSame(root(), current());
            // Second step: set context on first executor
            Context context1 = root().with(STRING_KEY, "executor1");
            try (ContextScope ignored1 = context1.attach()) {
              phaser.arriveAndAwaitAdvance();
              assertSame(context1, current());
              // Third step: set context on second executor
              phaser.arriveAndAwaitAdvance();
              assertSame(context1, current());
              // Fourth step: set child context on first executor
              Context context11 = context1.with(STRING_KEY, "executor1.1");
              try (ContextScope ignored11 = context11.attach()) {
                phaser.arriveAndAwaitAdvance();
                assertSame(context11, current());
              }
            }
          } finally {
            // Complete the execution
            phaser.arriveAndDeregister();
          }
        });
    /*
     * Create second executor.
     */
    Future<?> future2 =
        executor.submit(() -> {
          try {
            // First step: check empty context
            phaser.arriveAndAwaitAdvance();
            assertSame(root(), current());
            // Second step: set context on first executor
            phaser.arriveAndAwaitAdvance();
            assertSame(root(), current());
            // Third step: set context on second executor
            Context context2 = root().with(STRING_KEY, "executor2");
            try (ContextScope ignored2 = context2.attach()) {
              phaser.arriveAndAwaitAdvance();
              assertSame(context2, current());
              // Fourth step: set child context on first executor
              phaser.arriveAndAwaitAdvance();
              assertSame(context2, current());
            }
          } finally {
            // Complete the execution
            phaser.arriveAndDeregister();
          }
        });
    /*
     * Run main thread.
     */
    // First step: check empty context
    phaser.arriveAndAwaitAdvance();
    assertSame(root(), current());
    // Second step: set context on first executor
    phaser.arriveAndAwaitAdvance();
    assertSame(root(), current());
    // Third step: set context on second executor
    phaser.arriveAndAwaitAdvance();
    assertSame(root(), current());
    // Fourth step: set child context on first executor
    phaser.arriveAndAwaitAdvance();
    assertSame(root(), current());
    // Complete execution and wait for the others
    phaser.arriveAndAwaitAdvance();
    executor.shutdown();
    // Check any test error in executors
    assertDoesNotThrow(() -> future1.get());
    assertDoesNotThrow(() -> future2.get());
  }

  @Test
  void testNonThreadInheritance() {
    Context context = root().with(STRING_KEY, "value");
    try (ContextScope ignored = context.attach()) {
      // Check new thread don't inherit from current context
      ExecutorService executor = Executors.newSingleThreadExecutor();
      Future<?> future = executor.submit(() -> assertSame(root(), current()));
      assertDoesNotThrow(() -> future.get());
    }
  }
}
