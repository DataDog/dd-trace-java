import static datadog.trace.agent.test.assertions.SpanMatcher.span;
import static datadog.trace.agent.test.assertions.TraceMatcher.trace;
import static datadog.trace.api.gateway.Events.EVENTS;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.amazonaws.services.lambda.runtime.Context;
import com.fasterxml.jackson.databind.ObjectMapper;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.test.server.http.JavaTestHttpServer;
import datadog.trace.api.DDSpanTypes;
import datadog.trace.api.config.GeneralConfig;
import datadog.trace.api.gateway.Flow;
import datadog.trace.api.gateway.RequestContextSlot;
import datadog.trace.api.gateway.SubscriptionService;
import datadog.trace.bootstrap.ActiveSubsystems;
import datadog.trace.bootstrap.InstrumentationErrors;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.instrumentation.aws.v1.lambda.LambdaInvocationHelper;
import datadog.trace.lambda.LambdaHandler;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.agent.ByteBuddyAgent;
import net.bytebuddy.dynamic.loading.ClassReloadingStrategy;
import net.bytebuddy.implementation.FixedValue;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@WithConfig(key = "_HANDLER", value = "Handler", env = true, addPrefix = false)
class LambdaNativeHandlerForkedTest extends AbstractInstrumentationTest {
  /** Exercise native advice only in this isolated test JVM; the production gate stays false. */
  @BeforeAll
  static void enableNativeTracingForTest() {
    new ByteBuddy()
        .redefine(LambdaInvocationHelper.class)
        .method(named("isNativeLambdaTracingEnabled"))
        .intercept(FixedValue.value(true))
        .make()
        .load(
            LambdaInvocationHelper.class.getClassLoader(),
            ClassReloadingStrategy.of(ByteBuddyAgent.getInstrumentation()));
  }

  @AfterAll
  static void restoreDevelopmentGate() throws Exception {
    ClassReloadingStrategy.of(ByteBuddyAgent.getInstrumentation())
        .reset(LambdaInvocationHelper.class);
  }

  private Context context() {
    return (Context)
        java.lang.reflect.Proxy.newProxyInstance(
            Context.class.getClassLoader(),
            new Class<?>[] {Context.class},
            (proxy, method, args) -> {
              switch (method.getName()) {
                case "getAwsRequestId":
                  return "native-request";
                case "getFunctionName":
                  return "MyFunction";
                case "getFunctionVersion":
                  return "1";
                default:
                  return method.getReturnType() == int.class ? 0 : null;
              }
            });
  }

  @Test
  void nativeHandlerPreservesInputAndParentsChildrenAcrossNestedAdapters() throws Exception {
    new HandlerStreamingWithChild()
        .handleRequest(
            new ByteArrayInputStream("{}".getBytes(StandardCharsets.UTF_8)),
            new ByteArrayOutputStream(),
            context());
    assertNull(AgentSpan.current());
    assertTrue(InstrumentationErrors.noErrors());
    assertTraces(
        trace(
            span()
                .operationName("aws.lambda")
                .resourceName("MyFunction")
                .type(DDSpanTypes.SERVERLESS),
            span().operationName("handler.work").childOfPrevious()));
  }

  @Test
  void throwingHandlerCleansUpForTheNextInvocation() throws Exception {
    assertThrows(
        Error.class,
        () ->
            new HandlerStreamingWithError()
                .handleRequest(
                    new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream(), context()));
    assertNull(AgentSpan.current());
    new HandlerStreamingNested()
        .handleRequest(
            new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream(), context());
    assertTrue(InstrumentationErrors.noErrors());
    assertTraces(
        trace(
            span()
                .operationName("aws.lambda")
                .resourceName("MyFunction")
                .type(DDSpanTypes.SERVERLESS)
                .error(true)),
        trace(
            span()
                .operationName("aws.lambda")
                .resourceName("MyFunction")
                .type(DDSpanTypes.SERVERLESS)
                .error(false)));
  }

  @Test
  @WithConfig(key = GeneralConfig.TRACE_AWS_LAMBDA_STRIP_CONTEXT_ENABLED, value = "true")
  void nativeHandlerStripsInjectedContextWhenEnabled() throws Exception {
    String event = "{\"detail\":{\"orderId\":42,\"_datadog\":{\"x-datadog-trace-id\":\"123\"}}}";
    LambdaHandlerInstrumentationTest.CapturingHandler handler =
        new LambdaHandlerInstrumentationTest.CapturingHandler();
    handler.handleRequest(
        new ByteArrayInputStream(event.getBytes(StandardCharsets.UTF_8)),
        new ByteArrayOutputStream(),
        context());
    ObjectMapper mapper = new ObjectMapper();
    assertEquals(
        mapper.readTree("{\"detail\":{\"orderId\":42}}"), mapper.readTree(handler.capturedBody));
    assertNull(AgentSpan.current());
    assertTraces(
        trace(
            span()
                .operationName("aws.lambda")
                .resourceName("MyFunction")
                .type(DDSpanTypes.SERVERLESS)));
  }

  @Test
  void nativeHandlerKeepsOriginalInputWhenStrippingIsDisabled() throws Exception {
    String event = "{\"detail\":{\"orderId\":42,\"_datadog\":{\"x-datadog-trace-id\":\"123\"}}}";
    ByteArrayInputStream input = new ByteArrayInputStream(event.getBytes(StandardCharsets.UTF_8));
    LambdaHandlerInstrumentationTest.CapturingHandler handler =
        new LambdaHandlerInstrumentationTest.CapturingHandler();
    handler.handleRequest(input, new ByteArrayOutputStream(), context());
    assertSame(input, handler.capturedStream);
    assertEquals(event, handler.capturedBody);
    assertNull(AgentSpan.current());
    assertTraces(
        trace(
            span()
                .operationName("aws.lambda")
                .resourceName("MyFunction")
                .type(DDSpanTypes.SERVERLESS)));
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void helperRunsAppSecWithoutLifecycleHttp(boolean handlerFails) throws Exception {
    AtomicInteger lifecycleRequests = new AtomicInteger();
    AppSecCallbacks callbacks = new AppSecCallbacks();
    JavaTestHttpServer extension =
        JavaTestHttpServer.httpServer(s ->
            s.handlers(h -> {
              h.post(
                  "/lambda/start-invocation",
                  api -> {
                    lifecycleRequests.incrementAndGet();
                    api.getResponse().status(200).send();
                  });
              h.post(
                  "/lambda/end-invocation",
                  api -> {
                    lifecycleRequests.incrementAndGet();
                    api.getResponse().status(200).send();
                  });
            }));
    SubscriptionService subscriptions =
        AgentTracer.get().getSubscriptionService(RequestContextSlot.APPSEC);
    boolean previousAppSec = ActiveSubsystems.APPSEC_ACTIVE;
    LambdaHandler.setExtensionBaseUrl(extension.getAddress().toString());
    try {
      ActiveSubsystems.APPSEC_ACTIVE = true;
      callbacks.register(subscriptions);
      String event =
          "{\"version\":\"2.0\",\"rawPath\":\"/\",\"headers\":{\"host\":\"api.example.com\"},\"requestContext\":{\"http\":{\"method\":\"GET\",\"path\":\"/\"}}}";
      ByteArrayInputStream input = new ByteArrayInputStream(event.getBytes(StandardCharsets.UTF_8));
      ByteArrayOutputStream output = new ByteArrayOutputStream();
      if (handlerFails) {
        assertThrows(
            Error.class,
            () ->
                new HandlerStreamingWritesResponseThenThrows()
                    .handleRequest(input, output, context()));
      } else {
        new HandlerStreamingWithApiGwResponse().handleRequest(input, output, context());
      }
      assertEquals(1, callbacks.requestStarts.get());
      assertEquals(handlerFails ? 0 : 1, callbacks.responseStarts.get());
      assertEquals(1, callbacks.requestEnds.get());
      assertEquals(0, lifecycleRequests.get());
      assertNull(AgentSpan.current());
      assertTrue(InstrumentationErrors.noErrors());
      assertTraces(
          trace(
              span()
                  .operationName("aws.lambda")
                  .resourceName("MyFunction")
                  .type(DDSpanTypes.SERVERLESS)
                  .error(handlerFails)));
    } finally {
      subscriptions.reset();
      ActiveSubsystems.APPSEC_ACTIVE = previousAppSec;
      LambdaHandler.setExtensionBaseUrl("http://127.0.0.1:8124");
      extension.close();
    }
  }

  // Keep callback signatures that mention bootstrap classes out of the instrumented test class.
  private static class AppSecCallbacks {
    final AtomicInteger requestStarts = new AtomicInteger();
    final AtomicInteger responseStarts = new AtomicInteger();
    final AtomicInteger requestEnds = new AtomicInteger();

    void register(SubscriptionService subscriptions) {
      subscriptions.registerCallback(
          EVENTS.requestStarted(),
          () -> {
            requestStarts.incrementAndGet();
            return new Flow.ResultFlow<>(new Object());
          });
      subscriptions.registerCallback(
          EVENTS.responseStarted(),
          (request, status) -> {
            responseStarts.incrementAndGet();
            return Flow.ResultFlow.empty();
          });
      subscriptions.registerCallback(
          EVENTS.requestEnded(),
          (request, spanInfo) -> {
            assertSame(spanInfo, AgentSpan.current());
            requestEnds.incrementAndGet();
            return Flow.ResultFlow.empty();
          });
    }
  }
}
