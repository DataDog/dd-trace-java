package com.datadog.aiguard;

import static java.util.Collections.emptyMap;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.api.aiguard.AIGuard;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.core.DDSpan;
import datadog.trace.core.scopemanager.ContextManagerInstaller;
import datadog.trace.core.scopemanager.ContinuableScopeManager;
import datadog.trace.test.junit.utils.context.LegacyContextTestingExtension;
import java.io.IOException;
import java.util.List;
import java.util.Properties;
import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.tabletest.junit.TableTest;

@ExtendWith(LegacyContextTestingExtension.class)
class AIGuardContextPropagationTest {
  private AgentTracer.TracerAPI originalTracer;
  private CoreTracer tracer;
  private ListWriter writer;

  @BeforeEach
  void setUp() {
    originalTracer = AgentTracer.get();
    writer = new ListWriter();
  }

  @AfterEach
  void tearDown() {
    AgentTracer.forceRegister(originalTracer);
    tracer.close();
  }

  @TableTest({
    "scenario                    | callerCaptureEnabled | outcome | scopeDepthLimit",
    "allow with evaluation scope | {true, false}        | ALLOW   | 100            ",
    "block with evaluation scope | {true, false}        | BLOCK   | 100            ",
    "error with evaluation scope | {true, false}        | ERROR   | 100            ",
    "allow at scope depth limit  | {true, false}        | ALLOW   | 1              ",
    "block at scope depth limit  | {true, false}        | BLOCK   | 1              ",
    "error at scope depth limit  | {true, false}        | ERROR   | 1              "
  })
  void isolatesHttpWorkAndRestoresCaller(
      boolean callerCaptureEnabled, Outcome outcome, int scopeDepthLimit) throws Exception {
    Properties properties = new Properties();
    properties.setProperty("trace.scope.depth.limit", Integer.toString(scopeDepthLimit));
    ContextManagerInstaller.registerForTesting(new ContinuableScopeManager(scopeDepthLimit, false));
    tracer =
        CoreTracer.builder()
            .withProperties(properties)
            .writer(writer)
            .strictTraceWrites(true)
            .build();
    AgentTracer.forceRegister(tracer);
    HttpUrl url = HttpUrl.get("http://localhost/evaluate");
    OkHttpClient client = mock(OkHttpClient.class);
    Call call = mock(Call.class);
    when(client.newCall(any(Request.class))).thenReturn(call);
    when(call.execute())
        .thenAnswer(invocation -> {
          DDSpan span = (DDSpan) AgentSpan.current();
          assertEquals(
              scopeDepthLimit == 1 ? "parent" : "ai_guard", span.getOperationName().toString());
          assertFalse(Context.isCaptureEnabled());
          if (outcome == Outcome.ERROR) {
            throw new IOException("Transport failed");
          }
          String action = outcome == Outcome.BLOCK ? "DENY" : "ALLOW";
          return new Response.Builder()
              .request(new Request.Builder().url(url).build())
              .protocol(Protocol.HTTP_1_1)
              .code(200)
              .message("OK")
              .body(
                  ResponseBody.create(
                      MediaType.get("application/json"),
                      "{\"data\":{\"attributes\":{\"action\":\""
                          + action
                          + "\",\"is_blocking_enabled\":true}}}"))
              .build();
        });
    AIGuardInternal evaluator = new AIGuardInternal(url, emptyMap(), client);
    List<AIGuard.Message> messages = singletonList(AIGuard.Message.message("user", "Hello"));
    AgentSpan parent = tracer.startSpan("test", "parent");
    try (ContextScope ignored = parent.attachWithContext()) {
      Context.setCaptureEnabled(callerCaptureEnabled);
      if (outcome == Outcome.ERROR) {
        assertThrows(
            AIGuard.AIGuardClientError.class,
            () -> evaluator.evaluate(messages, AIGuard.Options.DEFAULT));
      } else if (outcome == Outcome.BLOCK) {
        assertThrows(
            AIGuard.AIGuardAbortError.class,
            () -> evaluator.evaluate(messages, AIGuard.Options.DEFAULT));
      } else {
        assertEquals(
            AIGuard.Action.ALLOW,
            evaluator.evaluate(messages, AIGuard.Options.DEFAULT).getAction());
      }
      assertSame(parent, AgentSpan.current());
      assertEquals(callerCaptureEnabled, Context.isCaptureEnabled());
      verify(call).execute();
    } finally {
      parent.finish();
    }
    writer.waitForTraces(1);
    assertEquals(1, writer.size());
    assertEquals(2, writer.get(0).size());
    DDSpan evaluation =
        writer.get(0).stream()
            .filter(span -> "ai_guard".contentEquals(span.getOperationName()))
            .findFirst()
            .get();
    assertEquals(parent.getSpanId(), evaluation.getParentId());
    assertTrue(evaluation.isFinished());
  }

  enum Outcome {
    ALLOW,
    BLOCK,
    ERROR
  }
}
