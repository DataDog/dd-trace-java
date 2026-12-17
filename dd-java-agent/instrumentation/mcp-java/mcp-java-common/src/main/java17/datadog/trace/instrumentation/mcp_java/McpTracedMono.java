package datadog.trace.instrumentation.mcp_java;

import datadog.context.ContextScope;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import org.reactivestreams.Subscription;
import reactor.core.CoreSubscriber;
import reactor.core.publisher.Mono;
import reactor.util.context.Context;

public final class McpTracedMono<T> extends Mono<T> {
  private final Mono<T> delegate;
  private final Supplier<McpSpanData> spanStarter;
  private final BiFunction<McpSpanData, T, T> onSuccessTransform;
  private final BiConsumer<McpSpanData, Throwable> onErrorConsumer;

  public McpTracedMono(
      Mono<T> delegate,
      Supplier<McpSpanData> spanStarter,
      BiFunction<McpSpanData, T, T> onSuccessTransform,
      BiConsumer<McpSpanData, Throwable> onErrorConsumer) {
    this.delegate = delegate;
    this.spanStarter = spanStarter;
    this.onSuccessTransform = onSuccessTransform;
    this.onErrorConsumer = onErrorConsumer;
  }

  @Override
  public void subscribe(CoreSubscriber<? super T> actual) {
    McpSpanData spanData = spanStarter.get();
    if (spanData == null) {
      delegate.subscribe(actual);
      return;
    }
    try (ContextScope ignored = McpDecorator.DECORATE.activate(spanData)) {
      delegate.subscribe(
          new SpanFinishingSubscriber<>(actual, spanData, onSuccessTransform, onErrorConsumer));
    } catch (Throwable t) {
      if (onErrorConsumer != null) {
        onErrorConsumer.accept(spanData, t);
      }
      McpDecorator.DECORATE.finishSpan(spanData, t);
      throw t;
    }
  }

  private static final class SpanFinishingSubscriber<T> implements CoreSubscriber<T> {
    private final CoreSubscriber<? super T> actual;
    private final McpSpanData spanData;
    private final BiFunction<McpSpanData, T, T> onSuccessTransform;
    private final BiConsumer<McpSpanData, Throwable> onErrorConsumer;
    private final AtomicBoolean finished = new AtomicBoolean(false);

    private SpanFinishingSubscriber(
        CoreSubscriber<? super T> actual,
        McpSpanData spanData,
        BiFunction<McpSpanData, T, T> onSuccessTransform,
        BiConsumer<McpSpanData, Throwable> onErrorConsumer) {
      this.actual = actual;
      this.spanData = spanData;
      this.onSuccessTransform = onSuccessTransform;
      this.onErrorConsumer = onErrorConsumer;
    }

    @Override
    public Context currentContext() {
      return actual.currentContext();
    }

    @Override
    public void onSubscribe(Subscription s) {
      actual.onSubscribe(
          new Subscription() {
            @Override
            public void request(long n) {
              s.request(n);
            }

            @Override
            public void cancel() {
              try {
                if (finished.compareAndSet(false, true)) {
                  McpDecorator.DECORATE.finishSpan(spanData, null);
                }
              } finally {
                s.cancel();
              }
            }
          });
    }

    @Override
    public void onNext(T value) {
      T out = value;
      if (finished.compareAndSet(false, true)) {
        try {
          if (onSuccessTransform != null) {
            out = onSuccessTransform.apply(spanData, value);
          }
        } finally {
          McpDecorator.DECORATE.finishSpan(spanData, null);
        }
      }
      actual.onNext(out);
    }

    @Override
    public void onError(Throwable t) {
      if (finished.compareAndSet(false, true)) {
        try {
          if (onErrorConsumer != null) {
            onErrorConsumer.accept(spanData, t);
          }
        } finally {
          McpDecorator.DECORATE.finishSpan(spanData, t);
        }
      }
      actual.onError(t);
    }

    @Override
    public void onComplete() {
      if (finished.compareAndSet(false, true)) {
        McpDecorator.DECORATE.finishSpan(spanData, null);
      }
      actual.onComplete();
    }
  }
}
