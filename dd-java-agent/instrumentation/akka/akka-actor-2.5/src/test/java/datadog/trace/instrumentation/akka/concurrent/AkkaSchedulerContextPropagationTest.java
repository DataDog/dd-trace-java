package datadog.trace.instrumentation.akka.concurrent;

import static datadog.trace.agent.test.assertions.SpanMatcher.span;
import static datadog.trace.agent.test.assertions.TraceMatcher.SORT_BY_ANCESTRY;
import static datadog.trace.agent.test.assertions.TraceMatcher.trace;
import static datadog.trace.api.config.TraceInstrumentationConfig.TRACE_AKKA_SCHEDULER_ENABLED;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import akka.actor.ActorSystem;
import akka.actor.Cancellable;
import akka.testkit.TestKit;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import scala.concurrent.duration.Duration;

@WithConfig(key = TRACE_AKKA_SCHEDULER_ENABLED, value = "false")
class AkkaSchedulerContextPropagationTest extends AbstractInstrumentationTest {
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
      assertTrue(finished.await(10, SECONDS));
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
      TestKit.shutdownActorSystem(system, Duration.create(10, SECONDS), true);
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
                          if (!releaseLastRun.await(10, SECONDS)) {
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
      assertTrue(runsFinished.await(10, SECONDS));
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
      TestKit.shutdownActorSystem(system, Duration.create(10, SECONDS), true);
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
