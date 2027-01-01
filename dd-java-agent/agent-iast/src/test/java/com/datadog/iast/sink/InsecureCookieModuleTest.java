package com.datadog.iast.sink;

import static datadog.trace.api.iast.InstrumentationBridgeTestHelper.clearIastModules;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import com.datadog.iast.IastModuleImplJavaTestBase;
import com.datadog.iast.model.Vulnerability;
import com.datadog.iast.model.VulnerabilityType;
import datadog.trace.api.iast.InstrumentationBridge;
import datadog.trace.api.iast.util.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.tabletest.junit.TableTest;

class InsecureCookieModuleTest extends IastModuleImplJavaTestBase {
  private HttpResponseHeaderModuleImpl module;

  @BeforeEach
  void setup() {
    clearIastModules();
    module = new HttpResponseHeaderModuleImpl(dependencies);
    InstrumentationBridge.registerIastModule(new InsecureCookieModuleImpl());
  }

  @Test
  void reportInsecureCookieWithInsecureCookieModuleOnCookie() {
    // given
    Cookie cookie = Cookie.named("user-id").value("123").build();
    // when
    module.onCookie(cookie);
    // then
    ArgumentCaptor<Vulnerability> captor = ArgumentCaptor.forClass(Vulnerability.class);
    verify(reporter).report(any(), captor.capture());
    Vulnerability savedVul = captor.getValue();
    assertEquals(VulnerabilityType.INSECURE_COOKIE, savedVul.getType());
    assertNotNull(savedVul.getLocation());
    assertEquals(cookie.getCookieName(), savedVul.getEvidence().getValue());
  }

  @TableTest({
      "scenario                                                        | secure | value "
      + "| maxAge | expiresYear",
      "secure cookies are not vulnerable                               | true   | test  "
      + "|        |            ",
      "cookies without a value are not vulnerable                      | false  |       "
      + "|        |            ",
      "cookies with an empty value are not vulnerable                  | false  | ''    "
      + "|        |            ",
      "cookies with a maxAge of 0 are not vulnerable                   | false  | test  "
      + "| 0      |            ",
      "cookies with an expires year older than 2000 are not vulnerable | false  | test  "
      + "|        | 1970       "
  })
  void casesWhereNothingIsReportedDuringInsecureCookieModuleTestOnCookie(
      boolean secure,
      String value,
      Integer maxAge,
      Integer expiresYear
  ) {
    // given
    Cookie cookie = Cookie
      .named("user-id")
      .secure(secure)
      .value(value)
      .maxAge(maxAge)
      .expiresYear(expiresYear)
      .build();
    // when
    module.onCookie(cookie);
    // then
    verify(reporter, never()).report(any(), any(Vulnerability.class));
  }
}
