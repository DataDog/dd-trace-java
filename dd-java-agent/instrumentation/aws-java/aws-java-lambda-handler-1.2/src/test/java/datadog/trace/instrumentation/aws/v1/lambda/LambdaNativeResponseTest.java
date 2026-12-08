package datadog.trace.instrumentation.aws.v1.lambda;

import static datadog.trace.api.config.TracerConfig.TRACE_HTTP_SERVER_ERROR_STATUSES;
import static datadog.trace.api.gateway.Events.EVENTS;
import static datadog.trace.bootstrap.instrumentation.api.Tags.HTTP_STATUS;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.ContextScope;
import datadog.metrics.api.statsd.StatsDClient;
import datadog.trace.api.Config;
import datadog.trace.api.gateway.Flow;
import datadog.trace.api.gateway.RequestContextSlot;
import datadog.trace.bootstrap.ActiveSubsystems;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.util.DDJavaSpecification;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class LambdaNativeResponseTest extends DDJavaSpecification {
  private CoreTracer tracer() {
    return CoreTracer.builder()
        .writer(new ListWriter())
        .statsDClient(StatsDClient.NO_OP)
        .strictTraceWrites(true)
        .build();
  }

  private LambdaInvocationHelper invocation(CoreTracer tracer, Object event) {
    return LambdaInvocationHelper.start(
        tracer, Config.get(), event, "request", "function", "1", null);
  }

  private ByteArrayOutputStream response(String json) {
    ByteArrayOutputStream response = new ByteArrayOutputStream();
    byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
    response.write(bytes, 0, bytes.length);
    return response;
  }

  @ParameterizedTest
  @ValueSource(ints = {100, 200, 399, 404, 499, 500, 503, 599, 600})
  void genericStatusPreservesResponseBytesAndFunctionResource(int status) {
    CoreTracer tracer = tracer();
    try {
      LambdaInvocationHelper invocation = invocation(tracer, "{\"custom\":true}");
      ByteArrayOutputStream response =
          response("{\"statusCode\":" + status + ",\"body\":\"caf\u00e9\"}");
      byte[] original = response.toByteArray();
      try (ContextScope scope = invocation.activate()) {
        invocation.span().setResourceName("GET /route");
        invocation.onExit(response, null);
      } finally {
        invocation.finish();
      }
      assertEquals(Integer.toString(status), invocation.span().getTag(HTTP_STATUS).toString());
      assertEquals(status >= 500 && status <= 599, invocation.span().isError());
      assertEquals("function", invocation.span().getResourceName().toString());
      assertArrayEquals(original, response.toByteArray());
      assertNull(tracer.activeSpan());
    } finally {
      tracer.close();
    }
  }

  @ParameterizedTest
  @NullSource
  @ValueSource(
      strings = {
        "",
        "not JSON",
        "{",
        "[]",
        "{}",
        "{\"body\":\"ok\"}",
        "{\"statusCode\":\"503\"}",
        "{\"statusCode\":null}",
        "{\"statusCode\":true}",
        "{\"statusCode\":500.5}",
        "{\"statusCode\":500.0}",
        "{\"statusCode\":5e2}",
        "{\"statusCode\":499.99999999999999999999}",
        "{\"statusCode\":9223372036854775808}",
        "{\"statusCode\":503,}",
        "{\"statusCode\":0503}",
        "{\"statusCode\":503 \"body\":\"missing comma\"}",
        "{\"statusCode\":503} trailing"
      })
  void missingOrUnsupportedStatusDoesNotCreateAnError(String json) {
    CoreTracer tracer = tracer();
    try {
      LambdaInvocationHelper invocation = invocation(tracer, "{}");
      invocation.onExit(json == null ? null : response(json), null);
      invocation.finish();
      assertNull(invocation.span().getTag(HTTP_STATUS));
      assertFalse(invocation.span().isError());
    } finally {
      tracer.close();
    }
  }

  @Test
  void thrownErrorTakesPrecedenceOverPartiallyWrittenResponse() {
    CoreTracer tracer = tracer();
    try {
      LambdaInvocationHelper invocation = invocation(tracer, "{}");
      ByteArrayOutputStream response =
          new ByteArrayOutputStream() {
            @Override
            public synchronized String toString(String charset) {
              throw new AssertionError("A failed handler's partial response must not be inspected");
            }
          };
      byte[] bytes = "{\"statusCode\":200}".getBytes(StandardCharsets.UTF_8);
      response.write(bytes, 0, bytes.length);
      invocation.onExit(response, new IllegalStateException("handler failed"));
      invocation.finish();
      assertTrue(invocation.span().isError());
      assertNull(invocation.span().getTag(HTTP_STATUS));
      assertEquals("handler failed", invocation.span().getTag("error.message"));
      assertEquals(IllegalStateException.class.getName(), invocation.span().getTag("error.type"));
      assertArrayEquals(bytes, response.toByteArray());
    } finally {
      tracer.close();
    }
  }

  @Test
  void successfulResponseDoesNotClearAnExistingError() {
    CoreTracer tracer = tracer();
    try {
      LambdaInvocationHelper invocation = invocation(tracer, "{}");
      invocation.span().addThrowable(new IllegalStateException("application failure"));
      invocation.onExit(response("{\"statusCode\":200}"), null);
      invocation.finish();
      assertTrue(invocation.span().isError());
      assertEquals("application failure", invocation.span().getTag("error.message"));
      assertEquals("200", invocation.span().getTag(HTTP_STATUS).toString());
    } finally {
      tracer.close();
    }
  }

  @Test
  void unreadableResponseDoesNotBreakInvocationCleanup() {
    CoreTracer tracer = tracer();
    try {
      LambdaInvocationHelper invocation = invocation(tracer, "{}");
      ByteArrayOutputStream response =
          new ByteArrayOutputStream() {
            @Override
            public synchronized String toString(String charset) {
              throw new IllegalStateException("unreadable response");
            }
          };
      try (ContextScope scope = invocation.activate()) {
        invocation.onExit(response, null);
      } finally {
        invocation.finish();
      }
      assertNull(invocation.span().getTag(HTTP_STATUS));
      assertFalse(invocation.span().isError());
      assertNull(tracer.activeSpan());
      assertEquals("function", invocation.span().getResourceName().toString());
    } finally {
      tracer.close();
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  @WithConfig(key = TRACE_HTTP_SERVER_ERROR_STATUSES, value = "400-499")
  void generic5xxSurvivesAppSecFinalization(boolean callbackFails) {
    CoreTracer tracer = tracer();
    AgentTracer.TracerAPI previousTracer = AgentTracer.get();
    boolean previousAppSec = ActiveSubsystems.APPSEC_ACTIVE;
    AtomicInteger requestEnds = new AtomicInteger();
    IllegalStateException failure = new IllegalStateException("AppSec request end failed");
    try {
      AgentTracer.forceRegister(tracer);
      ActiveSubsystems.APPSEC_ACTIVE = true;
      tracer
          .getSubscriptionService(RequestContextSlot.APPSEC)
          .registerCallback(EVENTS.requestStarted(), () -> new Flow.ResultFlow<>(new Object()));
      tracer
          .getSubscriptionService(RequestContextSlot.APPSEC)
          .registerCallback(
              EVENTS.requestEnded(),
              (request, spanInfo) -> {
                assertSame(spanInfo, tracer.activeSpan());
                requestEnds.incrementAndGet();
                if (callbackFails) {
                  throw failure;
                }
                return Flow.ResultFlow.empty();
              });
      String event =
          "{\"version\":\"2.0\",\"rawPath\":\"/\",\"headers\":{\"host\":\"api.example.com\"},\"requestContext\":{\"http\":{\"method\":\"GET\",\"path\":\"/\"}}}";
      LambdaInvocationHelper invocation =
          invocation(tracer, new ByteArrayInputStream(event.getBytes(StandardCharsets.UTF_8)));
      ByteArrayOutputStream response = response("{\"statusCode\":503,\"body\":\"unavailable\"}");
      try (ContextScope scope = invocation.activate()) {
        invocation.onExit(response, null);
      } finally {
        invocation.finish();
      }
      assertEquals(1, requestEnds.get());
      assertEquals("503", invocation.span().getTag(HTTP_STATUS).toString());
      assertTrue(invocation.span().isError());
      assertEquals("function", invocation.span().getResourceName().toString());
      assertNull(tracer.activeSpan());
    } finally {
      ActiveSubsystems.APPSEC_ACTIVE = previousAppSec;
      AgentTracer.forceRegister(previousTracer);
      tracer.close();
    }
  }
}
