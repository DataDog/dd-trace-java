package datadog.trace.instrumentation.akka.concurrent;

import static datadog.trace.agent.test.assertions.SpanMatcher.span;
import static datadog.trace.agent.test.assertions.TraceAssertions.SORT_BY_START_TIME;
import static datadog.trace.agent.test.assertions.TraceMatcher.SORT_BY_ANCESTRY;
import static datadog.trace.agent.test.assertions.TraceMatcher.trace;
import static datadog.trace.api.config.TraceInstrumentationConfig.TRACE_AKKA_SCHEDULER_ENABLED;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static java.util.concurrent.TimeUnit.DAYS;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import akka.actor.ActorSystem;
import akka.actor.Cancellable;
import akka.testkit.TestKit;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import scala.concurrent.ExecutionContext;
import scala.concurrent.duration.Duration;

@WithConfig(key = TRACE_AKKA_SCHEDULER_ENABLED, value = "false")
class AkkaSchedulerContextPropagationTest extends AbstractInstrumentationTest {
  private static final int TEST_TIMEOUT_SECONDS = 10;

  boolean propagationEnabled() {
    return false;
  }

  @Test
  void scheduleOnce() throws Exception {
    ActorSystem system = ActorSystem.create("scheduler-once-test");
    CountDownLatch finished = new CountDownLatch(1);
    try {
      AgentSpan parent = startSpan("test", "parent");
      try (ContextScope ignored = activateSpan(parent)) {
        system
            .scheduler()
            .scheduleOnce(
                Duration.create(100, MILLISECONDS),
                () -> {
                  startSpan("test", "child").finish();
                  finished.countDown();
                },
                system.dispatcher());
      } finally {
        parent.finish();
      }
      assertTrue(finished.await(TEST_TIMEOUT_SECONDS, SECONDS));
      if (propagationEnabled()) {
        assertTraces(
            trace(
                SORT_BY_ANCESTRY,
                span().operationName("parent").root(),
                span().operationName("child").childOf(parent.getSpanId())));
      } else {
        assertTraces(
            trace(span().operationName("parent").root()),
            trace(span().operationName("child").root()));
      }
    } finally {
      TestKit.shutdownActorSystem(system, Duration.create(TEST_TIMEOUT_SECONDS, SECONDS), true);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void cancelledPendingTaskDoesNotKeepTraceOpen(boolean repeating) {
    ActorSystem system = ActorSystem.create("scheduler-cancel-test");
    Cancellable schedule = null;
    try {
      AgentSpan parent = startSpan("test", "parent");
      try (ContextScope ignored = activateSpan(parent)) {
        Runnable task = () -> fail("Cancelled task ran");
        schedule =
            repeating
                ? system
                    .scheduler()
                    .schedule(
                        Duration.create(1, DAYS),
                        Duration.create(1, DAYS),
                        task,
                        system.dispatcher())
                : system
                    .scheduler()
                    .scheduleOnce(Duration.create(1, DAYS), task, system.dispatcher());
      } finally {
        parent.finish();
      }
      assertTrue(schedule.cancel());
      assertTrue(schedule.isCancelled());
      assertTraces(trace(span().operationName("parent").root()));
    } finally {
      if (schedule != null) {
        schedule.cancel();
      }
      TestKit.shutdownActorSystem(system, Duration.create(TEST_TIMEOUT_SECONDS, SECONDS), true);
    }
  }

  @Test
  void cancellingReusedRunnableDoesNotReleaseAnotherSchedule() {
    ActorSystem system = ActorSystem.create("scheduler-reuse-test");
    Runnable task =
        new Runnable() {
          @Override
          public void run() {
            fail("Cancelled task ran");
          }
        };
    Cancellable first = null;
    Cancellable second = null;
    try {
      AgentSpan firstParent = startSpan("test", "first-parent");
      try (ContextScope ignored = activateSpan(firstParent)) {
        first =
            system.scheduler().scheduleOnce(Duration.create(1, DAYS), task, system.dispatcher());
      } finally {
        firstParent.finish();
      }
      AgentSpan secondParent = startSpan("test", "second-parent");
      try (ContextScope ignored = activateSpan(secondParent)) {
        second =
            system.scheduler().scheduleOnce(Duration.create(1, DAYS), task, system.dispatcher());
      } finally {
        secondParent.finish();
      }
      assertTrue(second.cancel());
      if (propagationEnabled()) {
        assertTraces(trace(span().operationName("second-parent").root()));
      }
      assertTrue(first.cancel());
      assertTraces(
          SORT_BY_START_TIME,
          trace(span().operationName("first-parent").root()),
          trace(span().operationName("second-parent").root()));
    } finally {
      if (first != null) {
        first.cancel();
      }
      if (second != null) {
        second.cancel();
      }
      TestKit.shutdownActorSystem(system, Duration.create(TEST_TIMEOUT_SECONDS, SECONDS), true);
    }
  }

  @Test
  void rejectedScheduleDoesNotKeepTraceOpen() {
    ActorSystem system = ActorSystem.create("scheduler-stopped-test");
    TestKit.shutdownActorSystem(system, Duration.create(TEST_TIMEOUT_SECONDS, SECONDS), true);
    AgentSpan parent = startSpan("test", "parent");
    try (ContextScope ignored = activateSpan(parent)) {
      assertThrows(
          IllegalStateException.class,
          () ->
              system
                  .scheduler()
                  .scheduleOnce(
                      Duration.create(1, SECONDS),
                      () -> fail("Rejected task ran"),
                      system.dispatcher()));
    } finally {
      parent.finish();
    }
    assertTraces(trace(span().operationName("parent").root()));
  }

  @Test
  void rejectedExecutionDoesNotKeepTraceOpen() throws Exception {
    ActorSystem system = ActorSystem.create("scheduler-executor-reject-test");
    CountDownLatch rejected = new CountDownLatch(1);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    ExecutionContext executionContext =
        new ExecutionContext() {
          @Override
          public void execute(Runnable task) {
            throw new RejectedExecutionException("Test executor is stopped");
          }

          @Override
          public void reportFailure(Throwable throwable) {
            failure.set(throwable);
            rejected.countDown();
          }

          @Override
          public ExecutionContext prepare() {
            return this;
          }
        };
    try {
      AgentSpan parent = startSpan("test", "parent");
      try (ContextScope ignored = activateSpan(parent)) {
        system
            .scheduler()
            .scheduleOnce(
                Duration.create(100, MILLISECONDS),
                () -> fail("Rejected task ran"),
                executionContext);
      } finally {
        parent.finish();
      }
      assertTrue(rejected.await(TEST_TIMEOUT_SECONDS, SECONDS));
      assertInstanceOf(RejectedExecutionException.class, failure.get());
      assertTraces(trace(span().operationName("parent").root()));
    } finally {
      TestKit.shutdownActorSystem(system, Duration.create(TEST_TIMEOUT_SECONDS, SECONDS), true);
    }
  }

  @Test
  void repeatingScheduleStopsWithoutKeepingTraceOpen() throws Exception {
    ActorSystem system = ActorSystem.create("scheduler-repeating-test");
    CountDownLatch runsFinished = new CountDownLatch(3);
    CountDownLatch releaseLastRun = new CountDownLatch(1);
    AtomicInteger runs = new AtomicInteger();
    Cancellable schedule = null;
    try {
      AgentSpan parent = startSpan("test", "parent");
      try (ContextScope ignored = activateSpan(parent)) {
        schedule =
            system
                .scheduler()
                .schedule(
                    Duration.create(100, MILLISECONDS),
                    Duration.create(100, MILLISECONDS),
                    () -> {
                      int run = runs.incrementAndGet();
                      startSpan("test", "run-" + run).finish();
                      runsFinished.countDown();
                      if (run == 3) {
                        try {
                          if (!releaseLastRun.await(TEST_TIMEOUT_SECONDS, SECONDS)) {
                            throw new IllegalStateException("Timed out waiting to cancel schedule");
                          }
                        } catch (InterruptedException e) {
                          Thread.currentThread().interrupt();
                          throw new IllegalStateException(e);
                        }
                      }
                    },
                    system.dispatcher());
      } finally {
        parent.finish();
      }
      assertTrue(runsFinished.await(TEST_TIMEOUT_SECONDS, SECONDS));
      assertTrue(schedule.cancel());
      assertTrue(schedule.isCancelled());
      releaseLastRun.countDown();
      if (propagationEnabled()) {
        assertTraces(
            trace(
                SORT_BY_ANCESTRY,
                span().operationName("parent").root(),
                span().operationName("run-1").childOf(parent.getSpanId()),
                span().operationName("run-2").childOf(parent.getSpanId()),
                span().operationName("run-3").childOf(parent.getSpanId())));
      } else {
        assertTraces(
            trace(span().operationName("parent").root()),
            trace(span().operationName("run-1").root()),
            trace(span().operationName("run-2").root()),
            trace(span().operationName("run-3").root()));
      }
      assertEquals(3, runs.get());
    } finally {
      if (schedule != null) {
        schedule.cancel();
      }
      releaseLastRun.countDown();
      TestKit.shutdownActorSystem(system, Duration.create(TEST_TIMEOUT_SECONDS, SECONDS), true);
    }
  }
}

@WithConfig(key = TRACE_AKKA_SCHEDULER_ENABLED, value = "true")
class AkkaSchedulerEnabledForkedTest extends AkkaSchedulerContextPropagationTest {
  @Override
  boolean propagationEnabled() {
    return true;
  }
}
