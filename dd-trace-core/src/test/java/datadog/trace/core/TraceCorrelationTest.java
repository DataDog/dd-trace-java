package datadog.trace.core;

import static datadog.trace.api.config.TraceInstrumentationConfig.TRACE_128_BIT_TRACEID_LOGGING_ENABLED;
import static datadog.trace.api.config.TracerConfig.TRACE_128_BIT_TRACEID_GENERATION_ENABLED;
import static org.junit.jupiter.api.Assertions.assertEquals;

import datadog.context.ContextScope;
import datadog.trace.api.DDTraceId;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

public class TraceCorrelationTest extends DDCoreJavaSpecification {

  @ValueSource(booleans = {true, false})
  @ParameterizedTest
  void getTraceIdWithoutTrace(boolean log128bTraceId) {
    WithConfigExtension.injectSysConfig(
        TRACE_128_BIT_TRACEID_GENERATION_ENABLED, String.valueOf(log128bTraceId));
    WithConfigExtension.injectSysConfig(
        TRACE_128_BIT_TRACEID_LOGGING_ENABLED, String.valueOf(log128bTraceId));

    CoreTracer tracer = tracerBuilder().writer(new ListWriter()).build();
    AgentTracer.forceRegister(tracer);
    AgentSpan span = tracer.buildSpan("datadog", "test").start();
    ContextScope scope = span.attachWithContext();
    scope.close();

    assertEquals("0", tracer.getTraceId());

    span.finish();
    tracer.close();
  }

  @ValueSource(booleans = {true, false})
  @ParameterizedTest
  void getTraceIdWithTrace(boolean log128bTraceId) {
    WithConfigExtension.injectSysConfig(
        TRACE_128_BIT_TRACEID_GENERATION_ENABLED, String.valueOf(log128bTraceId));
    WithConfigExtension.injectSysConfig(
        TRACE_128_BIT_TRACEID_LOGGING_ENABLED, String.valueOf(log128bTraceId));

    CoreTracer tracer = tracerBuilder().writer(new ListWriter()).build();
    AgentTracer.forceRegister(tracer);
    AgentSpan span = tracer.buildSpan("datadog", "test").start();
    ContextScope scope = span.attachWithContext();

    DDTraceId traceId = ((DDSpan) AgentSpan.fromScope(scope)).getTraceId();
    String formattedTraceId = log128bTraceId ? traceId.toHexString() : traceId.toString();
    assertEquals(formattedTraceId, tracer.getTraceId());

    scope.close();
    span.finish();
    tracer.close();
  }

  @Test
  void getSpanIdWithoutSpan() {
    CoreTracer tracer = tracerBuilder().writer(new ListWriter()).build();
    AgentTracer.forceRegister(tracer);
    AgentSpan span = tracer.buildSpan("datadog", "test").start();
    ContextScope scope = span.attachWithContext();
    scope.close();

    assertEquals("0", tracer.getSpanId());

    span.finish();
    tracer.close();
  }

  @Test
  void getSpanIdWithTrace() {
    CoreTracer tracer = tracerBuilder().writer(new ListWriter()).build();
    AgentTracer.forceRegister(tracer);
    AgentSpan span = tracer.buildSpan("datadog", "test").start();
    ContextScope scope = span.attachWithContext();

    assertEquals(
        Long.toString(((DDSpan) AgentSpan.fromScope(scope)).getSpanId()), tracer.getSpanId());

    scope.close();
    span.finish();
    tracer.close();
  }
}
