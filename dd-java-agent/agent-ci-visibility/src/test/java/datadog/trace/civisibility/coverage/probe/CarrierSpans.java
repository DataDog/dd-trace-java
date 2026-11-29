package datadog.trace.civisibility.coverage.probe;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import datadog.trace.api.civisibility.coverage.CoverageStore;
import datadog.trace.api.civisibility.domain.TestContext;
import datadog.trace.api.gateway.RequestContextSlot;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanContext;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.api.InternalSpanTypes;
import datadog.trace.bootstrap.instrumentation.api.TagContext;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Installs a tracer that records the carrier spans it starts: the store each one carries, and how
 * many traces they form. Closing it installs the tracer it replaced.
 */
final class CarrierSpans implements AutoCloseable {

  private final AgentTracer.TracerAPI replaced = AgentTracer.get();
  private final List<CoverageStore> carried = Collections.synchronizedList(new ArrayList<>());
  private final AtomicInteger traces = new AtomicInteger();
  private final AtomicInteger finished = new AtomicInteger();
  private final AtomicInteger otherTypes = new AtomicInteger();

  CarrierSpans() {
    AgentSpan span = mock(AgentSpan.class);
    when(span.spanContext()).thenReturn(mock(AgentSpanContext.class));
    when(span.setSpanType(any(CharSequence.class)))
        .thenAnswer(invocation -> {
          if (invocation.getArgument(0) != InternalSpanTypes.TEST_SHARED_COVERAGE) {
            otherTypes.incrementAndGet();
          }
          return span;
        });
    doAnswer(invocation -> finished.incrementAndGet()).when(span).finish();

    AgentTracer.SpanBuilder builder = mock(AgentTracer.SpanBuilder.class, RETURNS_SELF);
    when(builder.asChildOf(any()))
        .thenAnswer(invocation -> {
          // the first span of a carrier trace has no parent span
          if (invocation.getArgument(0) instanceof TagContext) {
            traces.incrementAndGet();
          }
          return builder;
        });
    when(builder.withRequestContextData(eq(RequestContextSlot.CI_VISIBILITY), any()))
        .thenAnswer(invocation -> {
          carried.add(((TestContext) invocation.getArgument(1)).getCoverageStore());
          return builder;
        });
    when(builder.start()).thenReturn(span);

    AgentTracer.TracerAPI tracer = mock(AgentTracer.TracerAPI.class);
    when(tracer.buildSpan(anyString(), any())).thenReturn(builder);
    AgentTracer.forceRegister(tracer);
  }

  /** The stores whose reports the spans carry, in the order the spans started. */
  List<CoverageStore> carried() {
    synchronized (carried) {
      return new ArrayList<>(carried);
    }
  }

  int traces() {
    return traces.get();
  }

  /** Whether every span that started has the carrier type and finished. */
  boolean allFinishedAsCarriers() {
    return otherTypes.get() == 0 && finished.get() == carried.size();
  }

  @Override
  public void close() {
    AgentTracer.forceRegister(replaced);
  }
}
