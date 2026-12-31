package datadog.trace.instrumentation.reactivestreams;

import static datadog.trace.agent.test.utils.TestContextStores.testContextStore;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import datadog.context.Context;
import datadog.context.ContextKey;
import datadog.context.ContextScope;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.instrumentation.reactivestreams.HandoffContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Publisher;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;

class ReactiveStreamsContextPropagationTest {
  private static final ContextKey<String> KEY = ContextKey.named("reactive-streams-test");
  private final Publisher<Object> publisher = new NoopPublisher();
  private final Subscriber<Object> subscriber = new NoopSubscriber();
  private final ContextStore<Publisher, HandoffContext> publisherContexts =
      testContextStore(Publisher.class, HandoffContext.class);
  private final ContextStore<Subscriber, Context> subscriberContexts =
      testContextStore(Subscriber.class, Context.class);

  @AfterEach
  void clearContexts() {
    publisherContexts.remove(publisher);
    subscriberContexts.remove(subscriber);
  }

  @Test
  void publisherCapturedContextOverridesActiveContext() {
    // A context was handed off on the publisher, confined to this (the producing) thread.
    final Context captured = Context.root().with(KEY, "captured");
    publisherContexts.put(publisher, HandoffContext.threadConfined(captured));
    // The current thread already carries a different, non-root active context.
    final Context active = Context.root().with(KEY, "active");
    try (ContextScope activeScope = active.attach()) {
      assertSame(active, Context.current());

      final ContextScope scope = ReactiveStreamsContextPropagation.captureOnSubscribe(
          publisher,
          subscriber,
          publisherContexts,
          subscriberContexts
      );
      try {
        // The captured context must win over the ambient active one
        assertNotNull(scope, "captured context should be attached over the active context");
        assertSame(captured, Context.current());
      } finally {
        if (scope != null) {
          scope.close();
        }
      }
      // Closing the scope restores the previously active context.
      assertSame(active, Context.current());
    }
    // The captured context is remembered for the subscriber, and consumed from the publisher store.
    assertSame(captured, subscriberContexts.get(subscriber));
    assertNull(publisherContexts.get(publisher));
  }

  @Test
  void publisherContextFromAnotherThreadIsIgnored() throws InterruptedException {
    // A thread-confined deposit from another thread (concurrent multicast subscribe) must be
    // ignored.
    final Context foreign = Context.root().with(KEY, "foreign");
    final Thread producer =
        new Thread(() -> publisherContexts.put(publisher, HandoffContext.threadConfined(foreign)));
    producer.start();
    producer.join();

    final Context active = Context.root().with(KEY, "active");
    try (ContextScope activeScope = active.attach()) {
      final ContextScope scope = ReactiveStreamsContextPropagation.captureOnSubscribe(
          publisher,
          subscriber,
          publisherContexts,
          subscriberContexts
      );
      if (scope != null) {
        scope.close();
      }
    }
    // The foreign deposit is ignored; the subscriber keeps this thread's active context.
    assertSame(active, subscriberContexts.get(subscriber));
  }

  @Test
  void anyThreadPublisherContextIsAdoptedAcrossThreads() throws InterruptedException {
    // An any-thread deposit (resilience4j/spring-messaging: attached early, subscribed later) is
    // adopted even when the subscribe runs on a different thread.
    final Context captured = Context.root().with(KEY, "captured");
    final Thread producer =
        new Thread(() -> publisherContexts.put(publisher, HandoffContext.anyThread(captured)));
    producer.start();
    producer.join();

    final ContextScope scope = ReactiveStreamsContextPropagation.captureOnSubscribe(
        publisher,
        subscriber,
        publisherContexts,
        subscriberContexts
    );
    if (scope != null) {
      scope.close();
    }
    // The any-thread deposit is adopted despite the cross-thread subscribe.
    assertSame(captured, subscriberContexts.get(subscriber));
  }

  @Test
  void signalActivationIsSkippedWhenAnotherContextIsActive() {
    subscriberContexts.put(subscriber, Context.root().with(KEY, "stored"));

    final Context active = Context.root().with(KEY, "active");
    try (ContextScope activeScope = active.attach()) {
      final ContextScope scope =
          ReactiveStreamsContextPropagation.activateOnSignal(subscriber, subscriberContexts);
      assertNull(scope, "must not override an already-active non-root context on a signal");
      assertSame(active, Context.current());
    }
  }

  @Test
  void signalActivationAttachesStoredContextWhenIdle() {
    final Context stored = Context.root().with(KEY, "stored");
    subscriberContexts.put(subscriber, stored);

    final ContextScope scope =
        ReactiveStreamsContextPropagation.activateOnSignal(subscriber, subscriberContexts);
    try {
      assertNotNull(scope);
      assertSame(stored, Context.current());
    } finally {
      if (scope != null) {
        scope.close();
      }
    }
  }

  private static final class NoopSubscriber implements Subscriber<Object> {
    @Override
    public void onSubscribe(final Subscription subscription) {}

    @Override
    public void onNext(final Object value) {}

    @Override
    public void onError(final Throwable throwable) {}

    @Override
    public void onComplete() {}
  }

  private static final class NoopPublisher implements Publisher<Object> {
    @Override
    public void subscribe(Subscriber<? super Object> subscriber) {}
  }
}
