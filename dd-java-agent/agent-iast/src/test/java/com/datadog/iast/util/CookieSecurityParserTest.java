package com.datadog.iast.util;

import static datadog.trace.api.iast.InstrumentationBridgeTestHelper.clearIastModules;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import com.datadog.iast.sink.InsecureCookieModuleImpl;
import com.datadog.iast.sink.NoHttpOnlyCookieModuleImpl;
import com.datadog.iast.sink.NoSameSiteCookieModuleImpl;
import datadog.trace.api.iast.InstrumentationBridge;
import datadog.trace.api.iast.util.Cookie;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class CookieSecurityParserTest {
  @BeforeEach
  void setup() {
    clearIastModules();
    InstrumentationBridge.registerIastModule(new InsecureCookieModuleImpl());
    InstrumentationBridge.registerIastModule(new NoHttpOnlyCookieModuleImpl());
    InstrumentationBridge.registerIastModule(new NoSameSiteCookieModuleImpl());
  }

  @TableTest({
      "scenario                          | header                                        "
      + "                                                                      | "
      + "cookieName | cookieValue   | isSecure | isHttpOnly | sameSite | expiresYear | "
      + "maxAge",
      "empty value                       | 'Set-Cookie: user-id='                        "
      + "                                                                      | user-id   "
      + " |               | false    | false      |          |             |       ",
      "no value                          | 'Set-Cookie: user-id'                         "
      + "                                                                      | user-id   "
      + " |               | false    | false      |          |             |       ",
      "empty quoted value                | 'Set-Cookie: user-id=\"\"'                    "
      + "                                                                      | user-id   "
      + " |               | false    | false      |          |             |       ",
      "value                             | 'Set-Cookie: user-id=7'                       "
      + "                                                                      | user-id   "
      + " | 7             | false    | false      |          |             |       ",
      "quoted value                      | 'Set-Cookie: user-id=\"7\"'                   "
      + "                                                                      | user-id   "
      + " | 7             | false    | false      |          |             |       ",
      "value with inner quotes           | 'Set-Cookie: user-id=7\"8\"'                  "
      + "                                                                      | user-id   "
      + " | '7\"8\"'      | false    | false      |          |             |       ",
      "secure                            | 'Set-Cookie: user-id=7;Secure'                "
      + "                                                                      | user-id   "
      + " | 7             | true     | false      |          |             |       ",
      "secure and http only              | 'Set-Cookie: user-id=7;Secure;HttpOnly'       "
      + "                                                                      | user-id   "
      + " | 7             | true     | true       |          |             |       ",
      "version                           | \"Set-Cookie: CUSTOMER=WILE_E_COYOTE; "
      + "version='1'\"                                                                 | "
      + "CUSTOMER   | WILE_E_COYOTE | false    | false      |          |             |     "
      + "  ",
      "expires, same site lax, http only | 'Set-Cookie: CUSTOMER=WILE_E_COYOTE; path=/; "
      + "expires=Wed, 21 Oct 2015 07:28:00 GMT;SameSite=Lax;HttpOnly'           | CUSTOMER "
      + "  | WILE_E_COYOTE | false    | true       | Lax      | 2015        |       ",
      "expires, secure                   | 'Set-Cookie: CUSTOMER=WILE_E_COYOTE; path=/; "
      + "expires=Wed, 21 Oct 2015 07:28:00 GMT; Secure'                         | CUSTOMER "
      + "  | WILE_E_COYOTE | true     | false      |          | 2015        |       ",
      "expires                           | 'Set-Cookie: CUSTOMER=WILE_E_COYOTE; path=/; "
      + "expires=Wed, 21 Oct 2015 07:28:00 GMT'                                 | CUSTOMER "
      + "  | WILE_E_COYOTE | false    | false      |          | 2015        |       ",
      "expires, same site strict         | 'Set-Cookie: CUSTOMER=WILE_E_COYOTE; path=/; "
      + "expires=Wed, 21 Oct 2015 07:28:00 GMT; path=\"/acme\";SameSite=Strict' | CUSTOMER "
      + "  | WILE_E_COYOTE | false    | false      | Strict   | 2015        |       ",
      "bad expires                       | 'Set-Cookie: CUSTOMER=WILE_E_COYOTE; path=/; "
      + "expires=BAD; path=\"/acme\";SameSite=Strict'                           | CUSTOMER "
      + "  | WILE_E_COYOTE | false    | false      | Strict   |             |       ",
      "max age, same site lax, http only | 'Set-Cookie: CUSTOMER=WILE_E_COYOTE; path=/; "
      + "Max-Age=3;SameSite=Lax;HttpOnly'                                       | CUSTOMER "
      + "  | WILE_E_COYOTE | false    | true       | Lax      |             | 3     ",
      "max age, secure                   | 'Set-Cookie: CUSTOMER=WILE_E_COYOTE; path=/; "
      + "Max-Age=3; Secure'                                                     | CUSTOMER "
      + "  | WILE_E_COYOTE | true     | false      |          |             | 3     ",
      "max age                           | 'Set-Cookie: CUSTOMER=WILE_E_COYOTE; path=/; "
      + "Max-Age=3'                                                             | CUSTOMER "
      + "  | WILE_E_COYOTE | false    | false      |          |             | 3     ",
      "max age, same site strict         | 'Set-Cookie: CUSTOMER=WILE_E_COYOTE; path=/; "
      + "Max-Age=3; path=\"/acme\";SameSite=Strict'                             | CUSTOMER "
      + "  | WILE_E_COYOTE | false    | false      | Strict   |             | 3     ",
      "bad max age                       | 'Set-Cookie: CUSTOMER=WILE_E_COYOTE; path=/; "
      + "Max-Age=BAD; path=\"/acme\";SameSite=Strict'                           | CUSTOMER "
      + "  | WILE_E_COYOTE | false    | false      | Strict   |             |       "
  })
  void parsingSingleCookieHeader(
      String header,
      String cookieName,
      String cookieValue,
      boolean isSecure,
      boolean isHttpOnly,
      String sameSite,
      Integer expiresYear,
      Integer maxAge
  ) {
    // when
    List<Cookie> badCookies = CookieSecurityParser.parse(header);
    Cookie badCookie = badCookies.get(0);
    // then
    assertEquals(cookieName, badCookie.getCookieName());
    assertEquals(cookieValue, badCookie.getCookieValue());
    assertEquals(isSecure, badCookie.isSecure());
    assertEquals(isHttpOnly, badCookie.isHttpOnly());
    assertEquals(sameSite, badCookie.getSameSite());
    assertEquals(maxAge, badCookie.getMaxAge());
    assertEquals(expiresYear, badCookie.getExpiresYear());
  }

  @TableTest({
      "scenario    | headerValue                                                         "
      + "                               ",
      "set-cookie  | \"Set-Cookie: A=1;Secure;HttpOnly=true;SameSite=Strict;version='1',"
      + "B=2;Secure;SameSite=Strict,C=3\"",
      "set-cookie2 | 'Set-Cookie2: A=1;Secure;HttpOnly=true;SameSite=Strict,B=2;Secure;"
      + "SameSite=Strict,C=3'             "
  })
  void parsingMultiCookieHeader(String headerValue) {
    // when
    List<Cookie> badCookies = CookieSecurityParser.parse(headerValue);
    // then
    assertEquals(3, badCookies.size());

    Cookie first = badCookies.get(0);
    assertEquals("A", first.getCookieName());
    assertTrue(first.isSecure());
    assertTrue(first.isHttpOnly());
    assertEquals("Strict", first.getSameSite());

    Cookie second = badCookies.get(1);
    assertEquals("B", second.getCookieName());
    assertTrue(second.isSecure());
    assertFalse(second.isHttpOnly());
    assertEquals("Strict", second.getSameSite());

    Cookie third = badCookies.get(2);
    assertEquals("C", third.getCookieName());
    assertFalse(third.isSecure());
    assertFalse(third.isHttpOnly());
    assertNull(third.getSameSite());
  }

  @Test
  void parsingWrongHeader() {
    // when
    List<Cookie> cookies = CookieSecurityParser.parse("Un-Set-Cookie: user-id=7");
    // then
    assertTrue(cookies.isEmpty());
  }

  @TableTest({
    "scenario             | header                             ",
    "empty attributes     | 'Set-Cookie: user-id=7;;;Secure;;' ",
    "malformed attributes | 'Set-Cookie: user-id=7;Secure===;;'"
  })
  void parsingBadlyFormattedCookies(String header) {
    // when
    List<Cookie> cookies = CookieSecurityParser.parse(header);
    // then
    assertEquals(1, cookies.size());
    Cookie cookie = cookies.get(0);
    assertEquals("user-id", cookie.getCookieName());
    assertTrue(cookie.isSecure());
  }
}
