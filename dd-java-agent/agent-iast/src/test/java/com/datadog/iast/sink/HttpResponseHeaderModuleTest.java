package com.datadog.iast.sink;

import static com.datadog.iast.model.VulnerabilityType.INSECURE_COOKIE;
import static com.datadog.iast.model.VulnerabilityType.NO_HTTPONLY_COOKIE;
import static com.datadog.iast.model.VulnerabilityType.NO_SAMESITE_COOKIE;
import static com.datadog.iast.overhead.Operations.REPORT_VULNERABILITY;
import static datadog.trace.api.iast.InstrumentationBridgeTestHelper.clearIastModules;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.datadog.iast.IastModuleImplJavaTestBase;
import com.datadog.iast.IastRequestContext;
import com.datadog.iast.model.Vulnerability;
import com.datadog.iast.model.VulnerabilityType;
import com.datadog.iast.taint.TaintedObjects;
import datadog.trace.api.iast.InstrumentationBridge;
import datadog.trace.api.iast.sink.HeaderInjectionModule;
import datadog.trace.api.iast.sink.UnvalidatedRedirectModule;
import datadog.trace.api.iast.util.Cookie;
import datadog.trace.test.junit.utils.context.AllowContextTestingExtension;
import datadog.trace.test.junit.utils.context.LegacyContextTestingExtension;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.tabletest.junit.TableTest;

@ExtendWith({AllowContextTestingExtension.class, LegacyContextTestingExtension.class})
class HttpResponseHeaderModuleTest extends IastModuleImplJavaTestBase {

  private HttpResponseHeaderModuleImpl module;

  @BeforeEach
  void setup() {
    clearIastModules();
    module = new HttpResponseHeaderModuleImpl(dependencies);
    InstrumentationBridge.registerIastModule(module);
    InstrumentationBridge.registerIastModule(new InsecureCookieModuleImpl());
    InstrumentationBridge.registerIastModule(new NoHttpOnlyCookieModuleImpl());
    InstrumentationBridge.registerIastModule(new NoSameSiteCookieModuleImpl());
    InstrumentationBridge.registerIastModule(new HstsMissingHeaderModuleImpl(dependencies));
    InstrumentationBridge.registerIastModule(new UnvalidatedRedirectModuleImpl(dependencies));
    InstrumentationBridge.registerIastModule(new HeaderInjectionModuleImpl(dependencies));
  }

  @Test
  void checkQuotaIsConsumedCorrectly() {
    // given
    Cookie cookie = Cookie.named("user-id").value("123").build();

    // when
    module.onCookie(cookie);

    // then
    verify(tracer).currentContext();
    ArgumentCaptor<Vulnerability> captor = ArgumentCaptor.forClass(Vulnerability.class);
    verify(reporter, times(3)).report(any(), captor.capture());
    verifyNoMoreInteractions(tracer, reporter);
    Map<VulnerabilityType, Vulnerability> savedVul = new HashMap<>();
    for (Vulnerability vul : captor.getAllValues()) {
      savedVul.put(vul.getType(), vul);
    }
    assertCookieVulnerability(savedVul.get(INSECURE_COOKIE), INSECURE_COOKIE, cookie);
    assertCookieVulnerability(savedVul.get(NO_HTTPONLY_COOKIE), NO_HTTPONLY_COOKIE, cookie);
    assertCookieVulnerability(savedVul.get(NO_SAMESITE_COOKIE), NO_SAMESITE_COOKIE, cookie);
  }

  @TableTest({
    "scenario                         | header                    | value           | activeSpanCount",
    "cookie header                    | Set-Cookie                | user-id=7       | 3              ",
    "X-Content-Type-Options header    | X-Content-Type-Options    | nosniff         | 2              ",
    "Content-Type header              | Content-Type              | text/html       | 2              ",
    "Strict-Transport-Security header | Strict-Transport-Security | invalid max age | 2              ",
    "Authorization header             | Authorization             | Basic token     | 2              "
  })
  void exerciseOnHeader(String header, String value, int activeSpanCount) {
    // do not report in this test
    when(overheadController.consumeQuota(
            eq(REPORT_VULNERABILITY), eq(span), any(VulnerabilityType.class)))
        .thenReturn(false);

    // when
    module.onHeader(header, value);

    // then
    verify(tracer, times(activeSpanCount)).currentContext();
    verifyNoMoreInteractions(tracer, reporter);
  }

  @Test
  void exerciseIastRequestController() {
    // given
    TaintedObjects taintedObjects = mock(TaintedObjects.class);
    IastRequestContext requestContext = new IastRequestContext(taintedObjects);

    // when
    requestContext.setxForwardedProto("https");

    // then
    assertEquals("https", requestContext.getxForwardedProto());
  }

  @Test
  void exerciseIastRequestContext() {
    // given
    TaintedObjects taintedObjects = mock(TaintedObjects.class);

    // when
    IastRequestContext requestContext = new IastRequestContext(taintedObjects);
    requestContext.setxForwardedProto("https");
    requestContext.setContentType("text/html");
    requestContext.setxContentTypeOptions("nosniff");
    requestContext.getxContentTypeOptions();
    requestContext.setStrictTransportSecurity("max-age=2345");

    // then
    verifyNoInteractions(taintedObjects, tracer, reporter);
  }

  @Test
  void checkHttpResponseHeaderModuleCallsHeaderInjectionModuleOnHeader() {
    // given
    HeaderInjectionModule headerInjectionModule = mock(HeaderInjectionModule.class);
    InstrumentationBridge.registerIastModule(headerInjectionModule);
    String headerName = "headerName";
    String headerValue = "headerValue";

    // when
    module.onHeader(headerName, headerValue);

    // then
    verify(headerInjectionModule).onHeader(headerName, headerValue);
  }

  @TableTest({
    "scenario         | headerName | expected",
    "lower case       | location   | 1       ",
    "capitalized      | Location   | 1       ",
    "unrelated header | headerName | 0       "
  })
  void checkHttpResponseHeaderModuleCallsUnvalidatedRedirectModuleOnHeader(
      String headerName, int expected) {
    // given
    UnvalidatedRedirectModule unvalidatedRedirectModule = mock(UnvalidatedRedirectModule.class);
    InstrumentationBridge.registerIastModule(unvalidatedRedirectModule);
    String headerValue = "headerValue";

    // when
    module.onHeader(headerName, headerValue);

    // then
    verify(unvalidatedRedirectModule, times(expected)).onHeader(headerName, headerValue);
  }

  private static void assertCookieVulnerability(
      Vulnerability vul, VulnerabilityType expectedType, Cookie cookie) {
    assertNotNull(vul, "missing " + expectedType.name() + " vulnerability");
    assertEquals(expectedType, vul.getType());
    assertNotNull(vul.getLocation());
    assertEquals(cookie.getCookieName(), vul.getEvidence().getValue());
  }
}
