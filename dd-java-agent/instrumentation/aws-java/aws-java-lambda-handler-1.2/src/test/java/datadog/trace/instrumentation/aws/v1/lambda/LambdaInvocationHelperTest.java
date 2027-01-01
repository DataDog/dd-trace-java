package datadog.trace.instrumentation.aws.v1.lambda;

import static datadog.trace.api.config.GeneralConfig.SERVICE_NAME_SET_BY_USER;
import static datadog.trace.api.config.TracerConfig.TRACE_AWS_SERVICE_REPRESENTATION_ENABLED;
import static datadog.trace.api.gateway.Events.EVENTS;
import static datadog.trace.test.junit.utils.config.WithConfigExtension.injectSysConfig;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.Context;
import datadog.context.ContextScope;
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
import datadog.trace.test.junit.utils.context.LegacyContextTestingExtension;
import datadog.trace.test.util.DDJavaSpecification;
import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.tabletest.junit.TableTest;

@ExtendWith(LegacyContextTestingExtension.class)
@WithConfig(key = "service", value = "lambda-service")
class LambdaInvocationHelperTest extends DDJavaSpecification {
  private CoreTracer.CoreTracerBuilder tracerBuilder() {
    return CoreTracer.builder().statsDClient(StatsDClient.NO_OP).strictTraceWrites(true);
  }

  @Test
  void realInvocationParentsChildrenAndFinishesOnce() {
    ListWriter writer = new ListWriter();
    CoreTracer tracer = tracerBuilder().writer(writer).build();
    AgentTracer.TracerAPI previousTracer = AgentTracer.get();
    try {
      AgentTracer.forceRegister(tracer);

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
      AgentTracer.forceRegister(previousTracer);
      tracer.close();
    }
  }

  @Test
  void errorKeepsTheFunctionResourceAndScopeCleanup() {
    ListWriter writer = new ListWriter();
    CoreTracer tracer = tracerBuilder().writer(writer).build();
    AgentTracer.TracerAPI previousTracer = AgentTracer.get();
    try {
      AgentTracer.forceRegister(tracer);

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
      assertNull(AgentSpan.current());
      assertEquals(1, writer.size());
    } finally {
      AgentTracer.forceRegister(previousTracer);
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
}
