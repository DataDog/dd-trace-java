package datadog.trace.instrumentation.pekko.concurrent;

import static datadog.trace.agent.test.assertions.SpanMatcher.span;
import static datadog.trace.agent.test.assertions.TraceAssertions.SORT_BY_START_TIME;
import static datadog.trace.agent.test.assertions.TraceMatcher.SORT_BY_ANCESTRY;
import static datadog.trace.agent.test.assertions.TraceMatcher.trace;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.typesafe.config.ConfigFactory;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.apache.pekko.actor.AbstractActor;
import org.apache.pekko.actor.ActorCell;
import org.apache.pekko.actor.ActorRef;
import org.apache.pekko.actor.ActorRefWithCell;
import org.apache.pekko.actor.ActorSystem;
import org.apache.pekko.actor.Props;
import org.apache.pekko.dispatch.Mailbox;
import org.apache.pekko.testkit.javadsl.TestKit;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PekkoMailboxForkedTest extends AbstractInstrumentationTest {
  @ParameterizedTest
  @ValueSource(strings = {"thread-pool-executor", "fork-join-executor"})
  void eachMessageUsesItsOwnTraceContext(String executor) throws Exception {
    ActorSystem system =
        ActorSystem.create(
            "mailbox-test",
            ConfigFactory.parseString(
                "mailbox-dispatcher {\n"
                    + "  executor = "
                    + executor
                    + "\n"
                    + "  throughput = 2\n"
                    + "  throughput-deadline-time = 0ms\n"
                    + "}"));
    CompletableFuture<Void> releaseFirst = new CompletableFuture<>();
    try {
      ActorRef actor =
          system.actorOf(Props.create(Receiver.class).withDispatcher("mailbox-dispatcher"));
      CountDownLatch ready = new CountDownLatch(1);
      actor.tell((Runnable) ready::countDown, ActorRef.noSender());
      assertTrue(ready.await(10, TimeUnit.SECONDS), "Actor did not receive the warm-up message");

      // Wait for the mailbox to become idle so that the traced send schedules it.
      Mailbox mailbox = ((ActorCell) ((ActorRefWithCell) actor).underlying()).mailbox();
      new TestKit(system).awaitCond(Duration.ofSeconds(10), () -> !mailbox.isScheduled());

      CountDownLatch firstStarted = new CountDownLatch(1);
      Runnable first =
          () -> {
            startSpan("test", "first").finish();
            firstStarted.countDown();
            releaseFirst.join();
          };
      AgentSpan parent = startSpan("test", "parent");
      try (ContextScope ignored = activateSpan(parent)) {
        actor.tell(first, ActorRef.noSender());
      } finally {
        parent.finish();
      }

      // Queue the second message while the mailbox is still processing the first.
      assertTrue(
          firstStarted.await(10, TimeUnit.SECONDS), "Actor did not receive the first message");
      actor.tell((Runnable) () -> startSpan("test", "second").finish(), ActorRef.noSender());
      releaseFirst.complete(null);

      assertTraces(
          SORT_BY_START_TIME,
          trace(
              SORT_BY_ANCESTRY,
              span().root().operationName("parent"),
              span().childOfPrevious().operationName("first")),
          trace(span().root().operationName("second")));
    } finally {
      releaseFirst.complete(null);
      system.terminate();
      system.getWhenTerminated().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }
  }

  public static class Receiver extends AbstractActor {
    @Override
    public Receive createReceive() {
      return receiveBuilder().match(Runnable.class, Runnable::run).build();
    }
  }
}
