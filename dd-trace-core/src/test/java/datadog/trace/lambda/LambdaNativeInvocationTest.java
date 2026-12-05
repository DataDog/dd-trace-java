package datadog.trace.lambda;

import static datadog.trace.api.gateway.Events.EVENTS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.api.Config;
import datadog.trace.api.DDSpanTypes;
import datadog.trace.api.IdGenerationStrategy;
import datadog.trace.api.gateway.Flow;
import datadog.trace.api.gateway.RequestContextSlot;
import datadog.trace.bootstrap.ActiveSubsystems;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.core.DDCoreJavaSpecification;
import datadog.trace.core.DDSpan;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.tabletest.junit.TableTest;

@WithConfig(key = "service", value = "lambda-service")
class LambdaNativeInvocationTest extends DDCoreJavaSpecification {
  @Test
  void realInvocationParentsChildrenAndFinishesOnce() {
    ListWriter writer = new ListWriter();
    CoreTracer tracer = tracerBuilder().writer(writer).build();
    try {

      AgentTracer.LambdaInvocation invocation =
          LambdaInvocation.start(
              tracer,
              Config.get(),
              "{}",
              "request-1",
              "MyFunction",
              "42",
              "arn:aws:lambda:us-east-1:123:function:MyFunction");
      DDSpan span = (DDSpan) invocation.span();
      assertEquals("aws.lambda", span.getOperationName().toString());
      assertEquals("MyFunction", span.getResourceName().toString());
      assertEquals("lambda-service", span.getServiceName());
      assertEquals(DDSpanTypes.SERVERLESS, span.getSpanType());
      assertEquals("request-1", span.getTag("request_id"));
      assertNull(span.getTag("cold_start"));
      Context before = Context.current();
      try (ContextScope scope = invocation.activate()) {
        assertSame(span, AgentSpan.current());
        DDSpan child = (DDSpan) tracer.startSpan("test", "work");
        assertEquals(span.getSpanId(), child.getParentId());
        child.finish();
        invocation.onExit(null, null);
      }
      invocation.finish();
      invocation.finish();
      assertSame(before, Context.current());
      assertEquals(1, writer.size());
      assertEquals(2, writer.get(0).size());

    } finally {
      tracer.close();
    }
  }

  @Test
  void errorKeepsTheFunctionResourceAndScopeCleanup() {
    ListWriter writer = new ListWriter();
    CoreTracer tracer = tracerBuilder().writer(writer).build();
    try {

      AgentTracer.LambdaInvocation invocation =
          LambdaInvocation.start(tracer, Config.get(), "{}", "request-1", "function", "1", null);
      try (ContextScope scope = invocation.activate()) {
        invocation.span().setResourceName("GET /route");
        invocation.onExit(null, new IllegalStateException("handler failed"));
      } finally {
        invocation.finish();
      }
      assertTrue(invocation.span().isError());
      assertEquals("function", invocation.span().getResourceName().toString());
      assertNull(tracer.activeSpan());
      assertEquals(1, writer.size());
    } finally {
      tracer.close();
    }
  }

  @Test
  void hardcodedGateDoesNotCreateNativeInvocations() {
    CoreTracer tracer = tracerBuilder().build();
    try {
      assertFalse(tracer.isNativeLambdaTracingEnabled());
      assertNull(tracer.startLambdaInvocation("{}", "request-1", "function", "1", null));
    } finally {
      tracer.close();
    }
  }

  @TableTest({
    "userConfigured | resourceNames | expectedService",
    "true           | true          | lambda-service ",
    "true           | false         | lambda-service ",
    "false          | true          | myfunction     ",
    "false          | false         | aws.lambda     "
  })
  void resolvesTheLambdaService(
      boolean userConfigured, boolean resourceNames, String expectedService) {
    Config config = mock(Config.class);
    when(config.isServiceNameSetByUser()).thenReturn(userConfigured);
    when(config.getServiceName()).thenReturn("lambda-service");
    when(config.isAwsServiceRepresentationEnabled()).thenReturn(resourceNames);
    CoreTracer tracer = tracerBuilder().writer(new ListWriter()).build();
    try {
      AgentTracer.LambdaInvocation invocation =
          LambdaInvocation.start(tracer, config, "{}", "request", "MyFunction", "1", null);
      assertEquals(expectedService, invocation.span().getServiceName());
      invocation.onExit(null, null);
      invocation.finish();
    } finally {
      tracer.close();
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void failedSpanCreationClosesAppSecDataAndPreservesTheCause(boolean closeFails) throws Exception {
    IdGenerationStrategy ids = mock(IdGenerationStrategy.class);
    IllegalStateException failure = new IllegalStateException("cannot create span");
    when(ids.generateSpanId()).thenThrow(failure);
    Closeable appSecData = mock(Closeable.class);
    IOException closeFailure = new IOException("cannot close AppSec data");
    if (closeFails) {
      doThrow(closeFailure).when(appSecData).close();
    }
    CoreTracer tracer = tracerBuilder().idGenerationStrategy(ids).build();
    AgentTracer.TracerAPI previousTracer = AgentTracer.get();
    boolean previousAppSec = ActiveSubsystems.APPSEC_ACTIVE;
    try {
      AgentTracer.forceRegister(tracer);
      ActiveSubsystems.APPSEC_ACTIVE = true;
      tracer
          .getSubscriptionService(RequestContextSlot.APPSEC)
          .registerCallback(EVENTS.requestStarted(), () -> new Flow.ResultFlow<>(appSecData));
      String event =
          "{\"version\":\"2.0\",\"rawPath\":\"/\",\"headers\":{\"host\":\"api.example.com\"},\"requestContext\":{\"http\":{\"method\":\"GET\",\"path\":\"/\"}}}";
      assertSame(
          failure,
          assertThrows(
              IllegalStateException.class,
              () ->
                  LambdaInvocation.start(
                      tracer,
                      Config.get(),
                      new ByteArrayInputStream(event.getBytes(StandardCharsets.UTF_8)),
                      "request",
                      "MyFunction",
                      "1",
                      null)));
      verify(appSecData).close();
      assertEquals(closeFails ? 1 : 0, failure.getSuppressed().length);
      if (closeFails) {
        assertSame(closeFailure, failure.getSuppressed()[0]);
      }
    } finally {
      ActiveSubsystems.APPSEC_ACTIVE = previousAppSec;
      AgentTracer.forceRegister(previousTracer);
      tracer.close();
    }
  }
}
