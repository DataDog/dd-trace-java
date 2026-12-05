package datadog.trace.api.appsec.route;

import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static java.util.Collections.singletonList;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class JaxRsRequestMatchTest {

  @TableTest({
    "Scenario               | Raw base path              | Prefix        ",
    "null                   |                            |               ",
    "empty                  | ''                         | ''            ",
    "plain                  | '/ctx/api/'                | '/ctx/api/'   ",
    "escapes decoded        | '/my%20ctx/caf%C3%A9'      | '/my ctx/café'",
    "session id removed     | '/ctx;jsessionid=abc/api/' | '/ctx/api/'   ",
    "parameters removed     | '/ctx;x=y/api;a=1;b=2/'    | '/ctx/api/'   ",
    "encoded semicolon kept | '/a%3Bb/api/'              | '/a;b/api/'   "
  })
  void decodesTheBasePath(String rawBasePath, String prefix) {
    assertEquals(prefix, JaxRsRequestMatch.of(rawBasePath, null).prefix());
  }

  @TableTest({
    "Scenario              | Raw base path     ",
    "current segment       | '/ctx/./api/'     ",
    "parent segment        | '/ctx/../api/'    ",
    "encoded current       | '/a/%2E/b/'       ",
    "encoded parent        | '/ctx/%2e%2E/api/'",
    "dot before parameters | '/ctx/.;x=y/api/' ",
    "only a dot segment    | '/..'             ",
    "relative dot segment  | '.'               "
  })
  void aDotSegmentMakesThePrefixUnknown(String rawBasePath) {
    assertNull(JaxRsRequestMatch.of(rawBasePath, singletonMap("id", "1")));
  }

  @TableTest({
    "Scenario         | Raw base path       | Prefix             ",
    "leading dot      | '/ctx/.well-known/' | '/ctx/.well-known/'",
    "two leading dots | '/ctx/..a/'         | '/ctx/..a/'        ",
    "trailing dot     | '/ctx/a./'          | '/ctx/a./'         ",
    "three dots       | '/ctx/.../'         | '/ctx/.../'        ",
    "empty segments   | '//ctx//api/'       | '//ctx//api/'      ",
    "root             | '/'                 | '/'                "
  })
  void dotsInsideASegmentKeepThePrefix(String rawBasePath, String prefix) {
    assertEquals(prefix, JaxRsRequestMatch.of(rawBasePath, null).prefix());
  }

  @Test
  void noBoundValuesIsNull() {
    assertNull(JaxRsRequestMatch.of("/", null).boundValues());
    assertNull(JaxRsRequestMatch.of("/", emptyMap()).boundValues());
  }

  @Test
  void boundValuesAreNotCopied() {
    Map<String, Object> raw = new HashMap<>();
    raw.put("path", singletonList("a/b"));

    assertSame(raw, JaxRsRequestMatch.of("/", raw).boundValues());
  }

  @Test
  void presenceReadsTheBoundValuesWhenNeeded() {
    RouteTemplate template = JaxRsRouteParser.parse("/files/{path: .*}");
    Map<String, Object> raw = new HashMap<>();
    raw.put("path", new ArrayList<>(asList("a/b", "c")));
    JaxRsRequestMatch match = JaxRsRequestMatch.of("/", raw);

    // the first element of a List value counts
    assertEquals("/files/{path}", template.render(null, match.presenceFor(template)));
    // values are read when presence is resolved, not when the match is created
    raw.put("path", emptyList());
    assertEquals("/files", template.render(null, match.presenceFor(template)));
    raw.put("path", "/");
    assertEquals("/files/", template.render(null, match.presenceFor(template)));
    raw.remove("path");
    assertEquals("/files", template.render(null, match.presenceFor(template)));
  }

  @TableTest({
    "Scenario             | Value | Expected           ",
    "catch-all with value | 'a/b' | '/ctx/files/{path}'",
    "catch-all only slash | '/'   | '/ctx/files/'      ",
    "catch-all empty      | ''    | '/ctx/files'       "
  })
  void presenceComesFromTheBoundValues(String value, String expected) {
    RouteTemplate template = JaxRsRouteParser.parse("/files/{path: .*}");
    JaxRsRequestMatch match =
        JaxRsRequestMatch.of("/ctx/", singletonMap("path", singletonList(value)));

    assertEquals(expected, template.render(match.prefix(), match.presenceFor(template)));
  }

  @Test
  void presenceIsUnknownWithoutBoundValuesOrOptionalParts() {
    RouteTemplate catchAll = JaxRsRouteParser.parse("/files/{path: .*}");
    RouteTemplate plain = JaxRsRouteParser.parse("/users/{id}");
    JaxRsRequestMatch match = JaxRsRequestMatch.of("/", singletonMap("id", "1"));

    assertSame(PresenceResolver.UNKNOWN, JaxRsRequestMatch.of("/", null).presenceFor(catchAll));
    assertSame(
        PresenceResolver.UNKNOWN, JaxRsRequestMatch.of("/", emptyMap()).presenceFor(catchAll));
    assertSame(PresenceResolver.UNKNOWN, match.presenceFor(plain));
    assertSame(PresenceResolver.UNKNOWN, match.presenceFor(null));
  }
}
