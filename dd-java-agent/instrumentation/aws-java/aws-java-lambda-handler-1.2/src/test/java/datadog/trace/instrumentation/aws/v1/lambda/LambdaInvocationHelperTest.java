package datadog.trace.instrumentation.aws.v1.lambda;

import static datadog.trace.api.config.GeneralConfig.SERVICE_NAME_SET_BY_USER;
import static datadog.trace.api.config.TracerConfig.TRACE_AWS_SERVICE_REPRESENTATION_ENABLED;
import static datadog.trace.api.config.TracerConfig.TRACE_HTTP_SERVER_ERROR_STATUSES;
import static datadog.trace.api.gateway.Events.EVENTS;
import static datadog.trace.bootstrap.instrumentation.api.Tags.HTTP_STATUS;
import static datadog.trace.test.junit.utils.config.WithConfigExtension.injectSysConfig;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.json.JsonMapper;
import datadog.metrics.api.statsd.StatsDClient;
import datadog.trace.api.Config;
import datadog.trace.api.DDSpanTypes;
import datadog.trace.api.gateway.Flow;
import datadog.trace.api.gateway.RequestContextSlot;
import datadog.trace.bootstrap.ActiveSubsystems;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.core.DDSpan;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.util.DDJavaSpecification;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.tabletest.junit.TableTest;

@WithConfig(key = "service", value = "lambda-service")
class LambdaInvocationHelperTest extends DDJavaSpecification {
  private CoreTracer.CoreTracerBuilder tracerBuilder() {
    return CoreTracer.builder().statsDClient(StatsDClient.NO_OP).strictTraceWrites(true);
  }

  @Test
  void realInvocationParentsChildrenAndFinishesOnce() {
    ListWriter writer = new ListWriter();
    CoreTracer tracer = tracerBuilder().writer(writer).build();
    try {

      LambdaInvocationHelper invocation =
          LambdaInvocationHelper.start(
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

      LambdaInvocationHelper invocation =
          LambdaInvocationHelper.start(
              tracer, Config.get(), "{}", "request-1", "function", "1", null);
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
  void nativeTracingIsHardDisabled() {
    assertFalse(LambdaInvocationHelper.isNativeLambdaTracingEnabled());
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
    injectSysConfig(SERVICE_NAME_SET_BY_USER, Boolean.toString(userConfigured));
    injectSysConfig(TRACE_AWS_SERVICE_REPRESENTATION_ENABLED, Boolean.toString(resourceNames));
    Config config = Config.get();
    CoreTracer tracer = tracerBuilder().writer(new ListWriter()).build();
    try {
      LambdaInvocationHelper invocation =
          LambdaInvocationHelper.start(tracer, config, "{}", "request", "MyFunction", "1", null);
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
    IllegalStateException failure = new IllegalStateException("cannot create span builder");
    AtomicInteger closeCount = new AtomicInteger();
    IOException closeFailure = new IOException("cannot close AppSec data");
    Closeable appSecData =
        () -> {
          closeCount.incrementAndGet();
          if (closeFails) {
            throw closeFailure;
          }
        };
    CoreTracer tracer = tracerBuilder().build();
    AgentTracer.TracerAPI failingTracer =
        (AgentTracer.TracerAPI)
            Proxy.newProxyInstance(
                AgentTracer.TracerAPI.class.getClassLoader(),
                new Class<?>[] {AgentTracer.TracerAPI.class},
                (proxy, method, args) -> {
                  if (method.getName().equals("buildSpan")) {
                    throw failure;
                  }
                  try {
                    return method.invoke(tracer, args);
                  } catch (InvocationTargetException wrapper) {
                    throw wrapper.getCause();
                  }
                });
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
                  LambdaInvocationHelper.start(
                      failingTracer,
                      Config.get(),
                      new ByteArrayInputStream(event.getBytes(StandardCharsets.UTF_8)),
                      "request",
                      "MyFunction",
                      "1",
                      null)));
      assertEquals(1, closeCount.get());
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
  @ValueSource(
      longs = {
        Long.MIN_VALUE,
        Integer.MIN_VALUE,
        Short.MIN_VALUE - 1L,
        Short.MIN_VALUE,
        -1,
        0,
        100,
        200,
        399,
        404,
        499,
        500,
        503,
        599,
        600,
        Short.MAX_VALUE,
        Short.MAX_VALUE + 1L,
        Integer.MAX_VALUE,
        Long.MAX_VALUE
      })
  void genericStatusPreservesResponseBytesAndFunctionResource(long status) {
    CoreTracer tracer = tracerBuilder().writer(new ListWriter()).build();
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
      assertEquals(Long.toString(status), invocation.span().getTag(HTTP_STATUS).toString());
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
    CoreTracer tracer = tracerBuilder().writer(new ListWriter()).build();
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

  @TableTest({
    "Scenario                   | Json                                                       | Status",
    "status before body         | '{\"statusCode\":200,\"body\":{\"statusCode\":503}}'       | 200   ",
    "status after body          | '{\"body\":{\"statusCode\":200},\"statusCode\":503}'       | 503   ",
    "nested object only         | '{\"body\":{\"statusCode\":503}}'                          |       ",
    "nested array only          | '{\"records\":[{\"statusCode\":503}]}'                     |       ",
    "case sensitive key         | '{\"StatusCode\":503}'                                     |       ",
    "last duplicate wins        | '{\"statusCode\":200,\"statusCode\":503}'                  | 503   ",
    "last duplicate clears 5xx  | '{\"statusCode\":503,\"statusCode\":200}'                  | 200   ",
    "string clears earlier      | '{\"statusCode\":503,\"statusCode\":\"503\"}'              |       ",
    "boolean clears earlier     | '{\"statusCode\":503,\"statusCode\":true}'                 |       ",
    "null clears earlier        | '{\"statusCode\":503,\"statusCode\":null}'                 |       ",
    "float clears earlier       | '{\"statusCode\":503,\"statusCode\":500.5}'                |       ",
    "object clears earlier      | '{\"statusCode\":503,\"statusCode\":{\"statusCode\":503}}' |       ",
    "valid after string         | '{\"statusCode\":\"bad\",\"statusCode\":503}'              | 503   ",
    "valid after object         | '{\"statusCode\":{},\"statusCode\":503}'                   | 503   ",
    "escaped status key         | '{\"\\u0073tatusCode\":503}'                               | 503   ",
    "escaped duplicate wins     | '{\"statusCode\":503,\"\\u0073tatusCode\":200}'            | 200   ",
    "invalid body after status  | '{\"statusCode\":503,\"body\":[1,]}'                       |       ",
    "invalid body before status | '{\"body\":[1,],\"statusCode\":503}'                       |       "
  })
  void onlyTheLastTopLevelStatusIsRecorded(String json, Long expectedStatus) {
    assertResponseStatus(json, expectedStatus);
  }

  @TableTest({
    "Scenario              | Shape  | Valid status | Expected",
    "large array only      | array  | none         |         ",
    "array clears earlier  | array  | before       |         ",
    "valid after array     | array  | after        | 503     ",
    "large object only     | object | none         |         ",
    "object clears earlier | object | before       |         ",
    "valid after object    | object | after        | 503     ",
    "large string only     | string | none         |         ",
    "string clears earlier | string | before       |         ",
    "valid after string    | string | after        | 503     "
  })
  void skipsLargeUnsupportedStatusValues(String shape, String validStatus, Long expectedStatus) {
    String records = largeResponseRecords();
    String value;
    switch (shape) {
      case "array":
        value = records;
        break;
      case "object":
        value = "{\"records\":" + records + "}";
        break;
      case "string":
        value = JsonMapper.toJson(records);
        break;
      default:
        throw new IllegalArgumentException(shape);
    }
    String json =
        "{"
            + ("before".equals(validStatus) ? "\"statusCode\":503," : "")
            + "\"statusCode\":"
            + value
            + ("after".equals(validStatus) ? ",\"statusCode\":503" : "")
            + "}";
    assertResponseStatus(json, expectedStatus);
  }

  @ParameterizedTest
  @ValueSource(strings = {"missing", "first", "last"})
  void skipsLargeUnrelatedResponseValues(String statusPosition) {
    StringBuilder json = new StringBuilder("{");
    if ("first".equals(statusPosition)) {
      json.append("\"statusCode\":503,");
    }
    json.append("\"records\":").append(largeResponseRecords());
    if ("last".equals(statusPosition)) {
      json.append(",\"statusCode\":503");
    }
    ByteArrayOutputStream response = response(json.append('}').toString());
    byte[] original = response.toByteArray();
    CoreTracer tracer = tracerBuilder().writer(new ListWriter()).build();
    try {
      LambdaInvocationHelper invocation = invocation(tracer, "{}");
      invocation.onExit(response, null);
      invocation.finish();
      Object status = invocation.span().getTag(HTTP_STATUS);
      boolean hasStatus = !"missing".equals(statusPosition);
      assertEquals(hasStatus ? "503" : null, status == null ? null : status.toString());
      assertEquals(hasStatus, invocation.span().isError());
      assertArrayEquals(original, response.toByteArray());
    } finally {
      tracer.close();
    }
  }

  private void assertResponseStatus(String json, Long expectedStatus) {
    CoreTracer tracer = tracerBuilder().writer(new ListWriter()).build();
    try {
      LambdaInvocationHelper invocation = invocation(tracer, "{}");
      ByteArrayOutputStream response = response(json);
      byte[] original = response.toByteArray();
      invocation.onExit(response, null);
      invocation.finish();
      Object status = invocation.span().getTag(HTTP_STATUS);
      assertEquals(
          expectedStatus == null ? null : expectedStatus.toString(),
          status == null ? null : status.toString());
      assertEquals(
          expectedStatus != null && expectedStatus >= 500 && expectedStatus <= 599,
          invocation.span().isError());
      assertArrayEquals(original, response.toByteArray());
    } finally {
      tracer.close();
    }
  }

  private String largeResponseRecords() {
    StringBuilder records = new StringBuilder("[");
    for (int i = 0; i < 2048; i++) {
      if (i > 0) {
        records.append(',');
      }
      records.append("{\"text\":\"caf\u00e9\",\"values\":[true,null,2.5,{\"statusCode\":200}]}");
    }
    return records.append(']').toString();
  }

  @Test
  void thrownErrorTakesPrecedenceOverPartiallyWrittenResponse() {
    CoreTracer tracer = tracerBuilder().writer(new ListWriter()).build();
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
    CoreTracer tracer = tracerBuilder().writer(new ListWriter()).build();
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
    CoreTracer tracer = tracerBuilder().writer(new ListWriter()).build();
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
    CoreTracer tracer = tracerBuilder().writer(new ListWriter()).build();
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

  @TableTest({
    "Scenario                   | Depth | Leaf | Supported",
    "deep array                 | 64    | 0    | true     ",
    "deeper array               | 100   | 0    | true     ",
    "last supported array level | 126   | 0    | true     ",
    "first rejected array level | 127   | 0    | false    ",
    "128 nested arrays          | 128   | 0    | false    ",
    "256 nested arrays          | 256   | 0    | false    ",
    "empty array at limit       | 125   | '[]' | true     ",
    "empty array beyond limit   | 126   | '[]' | false    ",
    "empty object at limit      | 125   | '{}' | true     ",
    "empty object beyond limit  | 126   | '{}' | false    "
  })
  void responseNestingRespectsTheExtensionBudget(int depth, String leaf, boolean supported) {
    CoreTracer tracer = tracerBuilder().writer(new ListWriter()).build();
    try {
      LambdaInvocationHelper invocation = invocation(tracer, "{}");
      invocation.onExit(nestedResponse(depth, leaf), null);
      invocation.finish();
      Object status = invocation.span().getTag(HTTP_STATUS);
      assertEquals(supported ? "503" : null, status == null ? null : status.toString());
      assertEquals(supported, invocation.span().isError());
    } finally {
      tracer.close();
    }
  }

  private ByteArrayOutputStream nestedResponse(int depth, String leaf) {
    StringBuilder json = new StringBuilder("{\"statusCode\":503,\"body\":");
    for (int i = 0; i < depth; i++) {
      json.append('[');
    }
    json.append(leaf);
    for (int i = 0; i < depth; i++) {
      json.append(']');
    }
    return response(json.append('}').toString());
  }
}
