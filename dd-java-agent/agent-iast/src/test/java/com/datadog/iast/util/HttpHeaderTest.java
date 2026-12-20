package com.datadog.iast.util;

import static java.util.Locale.ROOT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class HttpHeaderTest {

  @ParameterizedTest(name = "{0}")
  @EnumSource(HttpHeader.class)
  void testThatHeadersAreNotCaseSensitive(HttpHeader header) {
    // given
    String name = header.name;

    // when
    HttpHeader sameName = HttpHeader.from(name);

    // then
    assertEquals(header, sameName);

    // when
    HttpHeader lowerHeader = HttpHeader.from(name.toLowerCase(ROOT));

    // then
    assertEquals(header, lowerHeader);

    // when
    HttpHeader upperHeader = HttpHeader.from(name.toUpperCase(ROOT));

    // then
    assertEquals(header, upperHeader);

    // when
    char[] mixedChars = name.toCharArray();
    for (int index = 0; index < mixedChars.length; index++) {
      if (index % 2 == 0) {
        mixedChars[index] = Character.toLowerCase(mixedChars[index]);
      } else {
        mixedChars[index] = Character.toUpperCase(mixedChars[index]);
      }
    }
    HttpHeader mixedHeader = HttpHeader.from(new String(mixedChars));

    // then
    assertEquals(header, mixedHeader);

    // when
    HttpHeader nonExisting = HttpHeader.from(name + "_");

    // then
    assertNull(nonExisting);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(HttpHeader.class)
  void ensureHeadersCanBeUsedInTheMap(HttpHeader header) {
    // when
    boolean matches = header.name.matches("[a-zA-Z0-9-]+");

    // then
    assertTrue(matches, header.name);
  }
}
