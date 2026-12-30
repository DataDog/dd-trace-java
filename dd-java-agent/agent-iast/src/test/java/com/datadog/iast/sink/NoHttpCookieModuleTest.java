package com.datadog.iast.sink;

import static datadog.trace.api.iast.InstrumentationBridgeTestHelper.clearIastModules;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.datadog.iast.IastModuleImplJavaTestBase;
import com.datadog.iast.model.Vulnerability;
import com.datadog.iast.model.VulnerabilityType;
import datadog.trace.api.iast.InstrumentationBridge;
import datadog.trace.api.iast.util.Cookie;
import datadog.trace.test.junit.utils.context.AllowContextTestingExtension;
import datadog.trace.test.junit.utils.context.LegacyContextTestingExtension;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;

@ExtendWith({AllowContextTestingExtension.class, LegacyContextTestingExtension.class})
class NoHttpCookieModuleTest extends IastModuleImplJavaTestBase {

  private HttpResponseHeaderModuleImpl module;

  @BeforeEach
  void setup() {
    clearIastModules();
    module = new HttpResponseHeaderModuleImpl(dependencies);
    InstrumentationBridge.registerIastModule(new NoHttpOnlyCookieModuleImpl());
  }

  @Test
  void reportNoHttpCookieWithNoHttpOnlyCookieModuleOnCookie() {
    // given
    Cookie cookie = Cookie.named("user-id").build();

    // when
    module.onCookie(cookie);

    // then
    verify(tracer).currentContext();
    ArgumentCaptor<Vulnerability> captor = ArgumentCaptor.forClass(Vulnerability.class);
    verify(reporter).report(any(), captor.capture());
    Vulnerability savedVul = captor.getValue();
    assertEquals(VulnerabilityType.NO_HTTPONLY_COOKIE, savedVul.getType());
    assertNotNull(savedVul.getLocation());
    assertEquals(cookie.getCookieName(), savedVul.getEvidence().getValue());
  }

  @Test
  void casesWhereNothingIsReportedDuringNoHttpModuleCookieOnCookie() {
    // given
    Cookie cookie = Cookie.named("user-id").secure(true).httpOnly(true).sameSite("Strict").build();

    // when
    module.onCookie(cookie);

    // then
    verify(tracer, never()).currentContext();
    verifyNoInteractions(reporter);
  }

  @Test
  void httpOnlyCookieIsNotReportedWithNoHttpOnlyCookieModuleOnCookie() {
    // given
    Cookie cookie = Cookie.named("user-id").httpOnly(true).build();

    // when
    module.onCookie(cookie);

    // then
    verify(tracer, never()).currentContext();
    verify(reporter, never()).report(any(), any(Vulnerability.class));
  }
}
