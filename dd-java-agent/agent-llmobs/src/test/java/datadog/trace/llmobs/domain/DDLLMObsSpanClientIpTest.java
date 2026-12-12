package datadog.trace.llmobs.domain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import datadog.context.ContextScope;
import datadog.trace.agent.tooling.TracerInstaller;
import datadog.trace.api.WellKnownTags;
import datadog.trace.api.gateway.RequestContext;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.ClientIpAddressData;
import datadog.trace.bootstrap.instrumentation.api.Tags;
import datadog.trace.core.CoreTracer;
import java.lang.reflect.Field;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Covers {@code http.client_ip} / {@code network.client.ip} on the LLMObs root span at finish. */
class DDLLMObsSpanClientIpTest {
  private static final String HTTP_CLIENT_IP = "_ml_obs_tag." + Tags.HTTP_CLIENT_IP;
  private static final String NETWORK_CLIENT_IP = "_ml_obs_tag." + Tags.NETWORK_CLIENT_IP;

  private static CoreTracer tracer;

  @BeforeAll
  static void installTracer() {
    tracer = CoreTracer.builder().build();
    TracerInstaller.forceInstallGlobalTracer(tracer);
  }

  @AfterAll
  static void closeTracer() {
    TracerInstaller.forceInstallGlobalTracer(null);
    tracer.close();
  }

  @Test
  void ipTagsAlreadyOnRootSpanAreCopied() {
    AgentSpan web = tracer.buildSpan("test", "web.request").start();
    web.setTag(Tags.HTTP_CLIENT_IP, "8.8.8.8");
    web.setTag(Tags.NETWORK_CLIENT_IP, "10.0.0.1");
    AgentSpan llm = finishLlmObsSpanUnder(web);

    assertEquals("8.8.8.8", llm.getTag(HTTP_CLIENT_IP));
    assertEquals("10.0.0.1", llm.getTag(NETWORK_CLIENT_IP));
  }

  @Test
  void stashedForwardedClientIpIsCopied() {
    AgentSpan web = webSpanWithStash(new ClientIpAddressData("10.0.0.1", "2.3.4.5"));
    AgentSpan llm = finishLlmObsSpanUnder(web);

    assertEquals("2.3.4.5", llm.getTag(HTTP_CLIENT_IP));
    assertEquals("10.0.0.1", llm.getTag(NETWORK_CLIENT_IP));
  }

  @Test
  void peerIpOnlyFillsNetworkClientIp() {
    AgentSpan web = webSpanWithStash(new ClientIpAddressData("10.0.0.1", null));
    AgentSpan llm = finishLlmObsSpanUnder(web);

    assertNull(llm.getTag(HTTP_CLIENT_IP));
    assertEquals("10.0.0.1", llm.getTag(NETWORK_CLIENT_IP));
  }

  @Test
  void noRootSpanOrNoIpAddsNoTags() {
    DDLLMObsSpan standalone = newLlmObsSpan();
    standalone.finish();
    assertNull(spanOf(standalone).getTag(HTTP_CLIENT_IP));
    assertNull(spanOf(standalone).getTag(NETWORK_CLIENT_IP));

    AgentSpan web = tracer.buildSpan("test", "web.request").start();
    AgentSpan llm = finishLlmObsSpanUnder(web);
    assertNull(llm.getTag(HTTP_CLIENT_IP));
    assertNull(llm.getTag(NETWORK_CLIENT_IP));
  }

  @Test
  void nestedLlmObsSpanIsNotEnriched() {
    AgentSpan web = tracer.buildSpan("test", "web.request").start();
    web.setTag(Tags.HTTP_CLIENT_IP, "8.8.8.8");
    try (ContextScope ignored = tracer.activateSpan(web)) {
      DDLLMObsSpan outer = newLlmObsSpan();
      DDLLMObsSpan nested = newLlmObsSpan();
      nested.finish();
      outer.finish();
      assertEquals("8.8.8.8", spanOf(outer).getTag(HTTP_CLIENT_IP));
      assertNull(spanOf(nested).getTag(HTTP_CLIENT_IP));
    } finally {
      web.finish();
    }
  }

  private static AgentSpan webSpanWithStash(ClientIpAddressData data) {
    AgentSpan web = tracer.buildSpan("test", "web.request").start();
    RequestContext requestContext = web.getRequestContext();
    if (requestContext != null) {
      requestContext.setClientIpAddressData(data);
    }
    return web;
  }

  private static AgentSpan finishLlmObsSpanUnder(AgentSpan web) {
    try (ContextScope ignored = tracer.activateSpan(web)) {
      DDLLMObsSpan llm = newLlmObsSpan();
      llm.finish();
      return spanOf(llm);
    } finally {
      web.finish();
    }
  }

  private static DDLLMObsSpan newLlmObsSpan() {
    WellKnownTags tags =
        new WellKnownTags("runtime-id", "hostname", "test", "service", "version", "java");
    return new DDLLMObsSpan(
        Tags.LLMOBS_WORKFLOW_SPAN_KIND, "flow", "test-ml-app", null, "service", tags);
  }

  private static AgentSpan spanOf(DDLLMObsSpan llmObsSpan) {
    try {
      Field field = DDLLMObsSpan.class.getDeclaredField("span");
      field.setAccessible(true);
      return (AgentSpan) field.get(llmObsSpan);
    } catch (ReflectiveOperationException error) {
      throw new AssertionError(error);
    }
  }
}
