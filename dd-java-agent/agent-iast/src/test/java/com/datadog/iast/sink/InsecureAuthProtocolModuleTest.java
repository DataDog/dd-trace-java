package com.datadog.iast.sink;

import static datadog.trace.api.iast.InstrumentationBridgeTestHelper.clearIastModules;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import com.datadog.iast.IastModuleImplJavaTestBase;
import com.datadog.iast.RequestEndedHandler;
import com.datadog.iast.model.Evidence;
import com.datadog.iast.model.Vulnerability;
import com.datadog.iast.model.VulnerabilityType;
import datadog.trace.api.TagMap;
import datadog.trace.api.gateway.Flow;
import datadog.trace.api.iast.InstrumentationBridge;
import datadog.trace.api.iast.sink.InsecureAuthProtocolModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.tabletest.junit.TableTest;

class InsecureAuthProtocolModuleTest extends IastModuleImplJavaTestBase {
  private static final String BASIC_HEADER_VALUE = "Basic YWxhZGRpbjpvcGVuc2VzYW1l";
  private static final String DIGEST_HEADER_VALUE =
      "Digest realm=\"testrealm@host.com\", qop=\"auth,auth-int\", nonce=\"dcd98b7102\", "
      + "opaque=\"5ccc069c\"";
  private InsecureAuthProtocolModule module;

  @BeforeEach
  void setup() {
    clearIastModules();
    module = new InsecureAuthProtocolModuleImpl(dependencies);
    InstrumentationBridge.registerIastModule(module);
  }

  // BASIC and DIGEST stand for BASIC_HEADER_VALUE and DIGEST_HEADER_VALUE
  @TableTest({
    "scenario          | value    | statusCode | expected              ",
    "no auth scheme    | anyValue | 200        |                       ",
    "basic auth        | BASIC    | 200        | Authorization : Basic ",
    "digest auth       | DIGEST   | 200        | Authorization : Digest",
    "digest, redirect  | DIGEST   | 302        | Authorization : Digest",
    "basic, not found  | BASIC    | 404        |                       ",
    "digest, not found | DIGEST   | 404        |                       "
  })
  void checkHeaderValueInjection(String value, int statusCode, String expected) {
    // given
    RequestEndedHandler handler = new RequestEndedHandler(dependencies);
    ctx.setAuthorization(headerValue(value));
    when(span.getTags()).thenReturn(TagMap.fromMap(singletonMap("http.status_code", statusCode)));
    // when
    Flow<Void> flow = handler.apply(reqCtx, span);
    // then
    assertEquals(Flow.Action.Noop.INSTANCE, flow.getAction());
    assertNull(flow.getResult());
    verify(traceSegment).setTagTop("_dd.iast.enabled", 1);
    if (expected != null) {
      ArgumentCaptor<Vulnerability> captor = ArgumentCaptor.forClass(Vulnerability.class);
      verify(reporter).report(any(), captor.capture());
      assertEvidence(captor.getValue(), expected);
    } else {
      verify(reporter, never()).report(any(), any());
    }
  }

  @Test
  void ignoreIfContextIsNull() {
    // when
    module.onRequestEnd(null, null);
    // then
    verifyNoInteractions(reporter, traceSegment);
  }

  private static String headerValue(String value) {
    switch (value) {
      case "BASIC":
        return BASIC_HEADER_VALUE;
      case "DIGEST":
        return DIGEST_HEADER_VALUE;
      default:
        return value;
    }
  }

  private static void assertVulnerability(Vulnerability vuln) {
    assertNotNull(vuln);
    assertEquals(VulnerabilityType.INSECURE_AUTH_PROTOCOL, vuln.getType());
    assertNotNull(vuln.getLocation());
  }

  private static void assertEvidence(Vulnerability vuln, String expected) {
    assertVulnerability(vuln);
    Evidence evidence = vuln.getEvidence();
    assertNotNull(evidence);
    assertEquals(expected, evidence.getValue());
  }
}
