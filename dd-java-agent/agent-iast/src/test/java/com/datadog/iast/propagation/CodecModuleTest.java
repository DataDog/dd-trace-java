package com.datadog.iast.propagation;

import static com.datadog.iast.taint.TaintUtils.addFromTaintFormat;
import static com.datadog.iast.taint.TaintUtils.fromTaintFormat;
import static com.datadog.iast.taint.TaintUtils.getStringFromTaintFormat;
import static com.datadog.iast.taint.TaintUtils.taintFormat;
import static datadog.trace.api.iast.VulnerabilityMarks.NOT_MARKED;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import com.datadog.iast.IastModuleImplJavaTestBase;
import com.datadog.iast.model.Range;
import com.datadog.iast.model.Source;
import com.datadog.iast.taint.Ranges;
import com.datadog.iast.taint.TaintedObject;
import com.datadog.iast.taint.TaintedObjects;
import datadog.trace.api.iast.InstrumentationBridge;
import datadog.trace.api.iast.propagation.CodecModule;
import java.io.UnsupportedEncodingException;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.tabletest.junit.TableTest;

class CodecModuleTest extends IastModuleImplJavaTestBase {
  /**
   * Token of the {@code context} column of {@link #urlCreation} for a {@code null} URL context.
   */
  private static final String NULL_CONTEXT = "null";
  private CodecModule module;

  @BeforeEach
  void setup() {
    module = new CodecModuleImpl();
    InstrumentationBridge.registerIastModule(module);
  }

  @ParameterizedTest(name = "{0} null")
  @MethodSource("nullResultArguments")
  void nullResult(String method, Consumer<CodecModule> call) {
    // when
    call.accept(module);
    // then
    verifyNoInteractions(tracer, span, reqCtx, traceSegment, reporter, overheadController);
  }

  static Stream<Arguments> nullResultArguments() {
    return Stream.of(
        arguments(
            "onUrlDecode",
            (Consumer<CodecModule>) codec -> codec.onUrlDecode("test", "utf-8", null)
        ),
        arguments(
            "onStringGetBytes",
            (Consumer<CodecModule>) codec -> codec.onStringGetBytes("test", "utf-8", null)
        ),
        arguments(
            "onStringFromBytes",
            (Consumer<CodecModule>) codec -> codec.onStringFromBytes(
                "test".getBytes(),
                0,
                2,
                "utf-8",
                null
            )
        ),
        arguments(
            "onBase64Encode",
            (Consumer<CodecModule>) codec -> codec.onBase64Encode("test".getBytes(), null)
        ),
        arguments(
            "onBase64Decode",
            (Consumer<CodecModule>) codec -> codec.onBase64Decode("test".getBytes(), null)
        )
    );
  }

  @ParameterizedTest(name = "{0} no context")
  @MethodSource("noContextArguments")
  void noContext(String method, Consumer<CodecModule> call) {
    doReturn(null).when(tracer).activeSpan();
    // when
    call.accept(module);
    // then
    verify(tracer).activeSpan();
  }

  static Stream<Arguments> noContextArguments() {
    return Stream.of(
        arguments(
            "onUrlDecode",
            (Consumer<CodecModule>) codec -> codec.onUrlDecode("test", "utf-8", "decoded")
        ),
        arguments(
            "onStringGetBytes",
            (Consumer<CodecModule>) codec -> codec.onStringGetBytes(
                "test",
                "utf-8",
                utf8Bytes("test")
            )
        ),
        arguments(
            "onStringFromBytes",
            (Consumer<CodecModule>) codec -> codec.onStringFromBytes(
                utf8Bytes("test"),
                0,
                2,
                "utf-8",
                "test"
            )
        ),
        arguments(
            "onBase64Encode",
            (Consumer<CodecModule>) codec -> codec.onBase64Encode(
                "test".getBytes(),
                "dGVzdA==".getBytes()
            )
        ),
        arguments(
            "onBase64Decode",
            (Consumer<CodecModule>) codec -> codec.onBase64Decode(
                "dGVzdA==".getBytes(),
                "test".getBytes()
            )
        )
    );
  }

  @SuppressWarnings("deprecation")
  @TableTest({
      "scenario                        | value                                           "
      + "                                                     | encoding",
      "untainted, default encoding     | https%3A%2F%2Fdatadoghq."
      + "com%2Faccount%2Flogin%3Fnext%3D%2Fci%2Ftest-services%3Fview%3Dbranches       |    "
      + "     ",
      "untainted, utf-8                | https%3A%2F%2Fdatadoghq."
      + "com%2Faccount%2Flogin%3Fnext%3D%2Fci%2Ftest-services%3Fview%3Dbranches       | "
      + "utf-8   ",
      "fully tainted, default encoding | ==>https%3A%2F%2Fdatadoghq."
      + "com%2Faccount%2Flogin%3Fnext%3D%2Fci%2Ftest-services%3Fview%3Dbranches<== |       "
      + "  ",
      "fully tainted, utf-8            | ==>https%3A%2F%2Fdatadoghq."
      + "com%2Faccount%2Flogin%3Fnext%3D%2Fci%2Ftest-services%3Fview%3Dbranches<== | utf-8 "
      + "  ",
      "partially tainted, default enc. | https%3A%2F%2Fdatadoghq."
      + "com%2Faccount%2F==>login<==%3Fnext%3D%2Fci%2Ftest-services%3Fview%3Dbranches |    "
      + "     ",
      "partially tainted, utf-8        | https%3A%2F%2Fdatadoghq."
      + "com%2Faccount%2F==>login<==%3Fnext%3D%2Fci%2Ftest-services%3Fview%3Dbranches | "
      + "utf-8   "
  })
  void onUrlDecode(String value, String encoding) throws UnsupportedEncodingException {
    // given
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    String parsed = addFromTaintFormat(taintedObjects, value);
    boolean isTainted = !parsed.equals(value);
    String result =
        encoding == null ? URLDecoder.decode(parsed) : URLDecoder.decode(parsed, encoding);
    // when
    module.onUrlDecode(parsed, encoding, result);
    // then
    TaintedObject tainted = taintedObjects.get(result);
    if (isTainted) {
      assertNotNull(tainted);
      assertEquals(result, tainted.get());
      assertEquals(1, tainted.getRanges().length);

      Range sourceRange = highestPriorityRange(taintedObjects, parsed);
      Range range = tainted.getRanges()[0];
      assertEquals(0, range.getStart());
      assertEquals(result.length(), range.getLength());
      assertEquals(sourceRange.getSource(), range.getSource());
    } else {
      assertNull(tainted);
    }
  }

  @TableTest({
    "scenario                        | value              | charset",
    "untainted, default charset      | Hello World!       |        ",
    "untainted, utf-8                | Hello World!       | utf-8  ",
    "fully tainted, default charset  | ==>Hello World!<== |        ",
    "fully tainted, utf-8            | ==>Hello World!<== | utf-8  ",
    "tainted suffix, default charset | Hello ==>World!<== |        ",
    "tainted suffix, utf-8           | Hello ==>World!<== | utf-8  ",
    "tainted prefix, default charset | ==>Hello<== World! |        ",
    "tainted prefix, utf-8           | ==>Hello<== World! | utf-8  "
  })
  void onStringGetBytes(String value, String charset) throws UnsupportedEncodingException {
    // given
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    String parsed = addFromTaintFormat(taintedObjects, value);
    boolean isTainted = !parsed.equals(value);
    byte[] result = charset == null ? parsed.getBytes() : parsed.getBytes(charset);
    // when
    module.onStringGetBytes(parsed, charset, result);
    // then
    assertTaintedBytes(taintedObjects, parsed, isTainted, result);
  }

  @TableTest({
    "scenario                        | value              | charset",
    "untainted, default charset      | Hello World!       |        ",
    "untainted, utf-8                | Hello World!       | utf-8  ",
    "fully tainted, default charset  | ==>Hello World!<== |        ",
    "fully tainted, utf-8            | ==>Hello World!<== | utf-8  ",
    "tainted suffix, default charset | Hello ==>World!<== |        ",
    "tainted suffix, utf-8           | Hello ==>World!<== | utf-8  ",
    "tainted prefix, default charset | ==>Hello<== World! |        ",
    "tainted prefix, utf-8           | ==>Hello<== World! | utf-8  "
  })
  void onStringFromBytes(String value, String charset) throws UnsupportedEncodingException {
    // given
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    String parsed = addFromTaintFormat(taintedObjects, value);
    boolean isTainted = !parsed.equals(value);
    byte[] buffer = charset == null ? parsed.getBytes() : parsed.getBytes(charset);
    if (isTainted) {
      taintedObjects.taint(buffer, taintedObjects.get(parsed).getRanges());
    }
    String result = charset == null ? new String(buffer) : new String(buffer, charset);
    // when
    module.onStringFromBytes(buffer, 0, buffer.length, charset, result);
    // then
    TaintedObject tainted = taintedObjects.get(result);
    if (isTainted) {
      assertNotNull(tainted);
      assertEquals(result, tainted.get());
      assertEquals(1, tainted.getRanges().length);

      Range sourceRange = highestPriorityRange(taintedObjects, parsed);
      Range range = tainted.getRanges()[0];
      assertEquals(0, range.getStart());
      assertEquals(result.length(), range.getLength());
      assertEquals(sourceRange.getSource(), range.getSource());
    } else {
      assertNull(tainted);
    }
  }

  @TableTest({
    "scenario             | value             ",
    "untainted            | Hello World!      ",
    "untainted again      | Hello World!      ",
    "fully tainted        | ==>Hello World!<==",
    "fully tainted again  | ==>Hello World!<==",
    "tainted suffix       | Hello ==>World!<==",
    "tainted suffix again | Hello ==>World!<==",
    "tainted prefix       | ==>Hello<== World!",
    "tainted prefix again | ==>Hello<== World!"
  })
  void onBase64Decode(String value) {
    // given
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    String parsed = addFromTaintFormat(taintedObjects, value);
    boolean isTainted = !parsed.equals(value);
    byte[] parsedBytes = Base64.getEncoder().encode(parsed.getBytes());
    if (isTainted) {
      taintedObjects.taint(parsedBytes, taintedObjects.get(parsed).getRanges());
    }
    byte[] result = Base64.getDecoder().decode(parsedBytes);
    // when
    module.onBase64Decode(parsedBytes, result);
    // then
    assertTaintedBytes(taintedObjects, parsed, isTainted, result);
  }

  @TableTest({
    "scenario             | value             ",
    "untainted            | Hello World!      ",
    "untainted again      | Hello World!      ",
    "fully tainted        | ==>Hello World!<==",
    "fully tainted again  | ==>Hello World!<==",
    "tainted suffix       | Hello ==>World!<==",
    "tainted suffix again | Hello ==>World!<==",
    "tainted prefix       | ==>Hello<== World!",
    "tainted prefix again | ==>Hello<== World!"
  })
  void onBase64Encode(String value) {
    // given
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    String parsed = addFromTaintFormat(taintedObjects, value);
    boolean isTainted = !parsed.equals(value);
    byte[] parsedBytes = parsed.getBytes();
    if (isTainted) {
      taintedObjects.taint(parsedBytes, taintedObjects.get(parsed).getRanges());
    }
    byte[] result = Base64.getEncoder().encode(parsedBytes);
    // when
    module.onBase64Encode(parsedBytes, result);
    // then
    assertTaintedBytes(taintedObjects, parsed, isTainted, result);
  }

  @Test
  void onStringFromBytesWithMultipleRanges() {
    // given
    Charset charset = StandardCharsets.UTF_8;
    String string = "Hello World!";
    // 1 byte pe char
    byte[] bytes = string.getBytes(charset);
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    Range[] ranges = {
        new Range(0, 5, new Source((byte) 0, "name1", "Hello"), NOT_MARKED),
        new Range(6, 6, new Source((byte) 1, "name2", "World!"), NOT_MARKED)
    };
    taintedObjects.taint(bytes, ranges);
    // when
    String hello = string.substring(0, 5);
    module.onStringFromBytes(bytes, 0, 5, charset.name(), hello);
    // then
    TaintedObject helloTainted = taintedObjects.get(hello);
    assertEquals(1, helloTainted.getRanges().length);
    Source helloSource = helloTainted.getRanges()[0].getSource();
    assertEquals((byte) 0, helloSource.getOrigin());
    assertEquals("name1", helloSource.getName());
    assertEquals("Hello", helloSource.getValue());
    // when
    String world = string.substring(6, 12);
    module.onStringFromBytes(bytes, 6, 6, charset.name(), world);
    // then
    TaintedObject worldTainted = taintedObjects.get(world);
    assertEquals(1, worldTainted.getRanges().length);
    Source worldSource = worldTainted.getRanges()[0].getSource();
    assertEquals((byte) 1, worldSource.getOrigin());
    assertEquals("name2", worldSource.getName());
    assertEquals("World!", worldSource.getValue());
  }

  @TableTest({
      "scenario                    | args                                                "
      + "                                  | expected                                      "
      + "                  ",
      "single string               | ['http://test.com/index?name=value#fragment']       "
      + "                                  | http://test.com/index?name=value#fragment     "
      + "                  ",
      "single string tainted start | ['==>http<==://test.com/index?name=value#fragment'] "
      + "                                  | ==>http<==://test.com/index?"
      + "name=value#fragment                 ",
      "single string tainted query | ['http://test.com/index?==>name=value<==#fragment'] "
      + "                                  | http://test.com/index?"
      + "==>name=value<==#fragment                 ",
      "components                  | ['http', 'user:password', 'test.com', '80', "
      + "'/index', 'name=value', 'fragment']       | http://user:password@test.com:"
      + "80/index?name=value#fragment      ",
      "components tainted scheme   | ['==>http<==', 'user:password', 'test.com', '80', "
      + "'/index', 'name=value', 'fragment'] | ==>http<==://user:password@test.com:"
      + "80/index?name=value#fragment",
      "components tainted query    | ['http', 'user:password', 'test.com', '80', "
      + "'/index', '==>name=value<==', 'fragment'] | http://user:password@test.com:"
      + "80/index?==>name=value<==#fragment"
  })
  void uriCreation(List<String> args, String expected) throws URISyntaxException {
    // given
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    String[] params = new String[args.size()];
    for (int index = 0; index < params.length; index++) {
      params[index] = addFromTaintFormat(taintedObjects, args.get(index));
    }
    URI uri = newUri(params);
    // when
    module.onUriCreate(uri, (Object[]) params);
    // then
    assertTaintedUrl(taintedObjects, uri, expected);
  }

  /**
   * The {@code context} column holds the URL context argument in taint format: blank when the URL
   * is built without context, {@link #NULL_CONTEXT} to pass a {@code null} context.
   */
  @TableTest({
      "scenario                                  | context                  | args       "
      + "                                                    | expected                    "
      + "                         ",
      "single string                             |                          | ['http:"
      + "//test.com/index?name=value#fragment']                  | http://test.com/index?"
      + "name=value#fragment            ",
      "single string tainted start               |                          | "
      + "['==>http<==://test.com/index?name=value#fragment']            | ==>http<==:"
      + "//test.com/index?name=value#fragment      ",
      "single string tainted query               |                          | ['http:"
      + "//test.com/index?==>name=value<==#fragment']            | http://test.com/index?"
      + "==>name=value<==#fragment      ",
      "components                                |                          | ['http', "
      + "'test.com', '80', '/index?name=value#fragment']       | http://test.com:80/index?"
      + "name=value#fragment         ",
      "components tainted protocol               |                          | "
      + "['==>http<==', 'test.com', '80', '/index?name=value#fragment'] | ==>http<==:"
      + "//test.com:80/index?name=value#fragment   ",
      "components tainted query                  |                          | ['http', "
      + "'test.com', '80', '/index?==>name=value<==#fragment'] | http://test.com:80/index?"
      + "==>name=value<==#fragment   ",
      "context                                   | http://test.com          | ['/index?"
      + "name=value#fragment']                                 | http://test.com/index?"
      + "name=value#fragment            ",
      "tainted context                           | ==>http<==://test.com    | ['/index?"
      + "name=value#fragment']                                 | ==>http<==://test."
      + "com/index?name=value#fragment      ",
      "context with tainted spec                 | http://test.com          | ['/index?"
      + "==>name=value<==#fragment']                           | http://test.com/index?"
      + "==>name=value<==#fragment      ",
      "tainted context with tainted spec         | ==>http<==://test.com    | ['/index?"
      + "==>name=value<==#fragment']                           | ==>http<==://test."
      + "com/index?==>name=value<==#fragment",
      "null context                              | 'null'                   | ['http:"
      + "//test.com/index?==>name=value<==#fragment']            | http://test.com/index?"
      + "==>name=value<==#fragment      ",
      "ignored tainted context                   | ==>http<==://ignored.com | ['http:"
      + "//test.com/index?name=value#fragment']                  | http://test.com/index?"
      + "name=value#fragment            ",
      "ignored tainted context, tainted protocol | ==>http<==://ignored.com | "
      + "['==>http<==://test.com/index?name=value#fragment']            | ==>http<==:"
      + "//test.com/index?name=value#fragment      ",
      "ignored tainted context, tainted query    | ==>http<==://ignored.com | ['http:"
      + "//test.com/index?==>name=value<==#fragment']            | http://test.com/index?"
      + "==>name=value<==#fragment      "
  })
  void urlCreation(String context, List<String> args, String expected) throws MalformedURLException {
    // given
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    List<Object> params = new ArrayList<>();
    if (context != null) {
      params.add(NULL_CONTEXT.equals(context) ? null : taintedUrl(taintedObjects, context));
    }
    for (String arg : args) {
      params.add(addFromTaintFormat(taintedObjects, arg));
    }
    URL url = newUrl(params);
    // when
    module.onUrlCreate(url, params.toArray());
    // then
    assertTaintedUrl(taintedObjects, url, expected);
  }

  private static byte[] utf8Bytes(String value) {
    return value.getBytes(StandardCharsets.UTF_8);
  }

  private static Range highestPriorityRange(TaintedObjects taintedObjects, Object source) {
    return Ranges.highestPriorityRange(taintedObjects.get(source).getRanges());
  }

  private static void assertTaintedBytes(
      TaintedObjects taintedObjects,
      String parsed,
      boolean isTainted,
      byte[] result
  ) {
    TaintedObject tainted = taintedObjects.get(result);
    if (isTainted) {
      assertNotNull(tainted);
      assertArrayEquals(result, (byte[]) tainted.get());
      assertEquals(1, tainted.getRanges().length);

      Range sourceRange = highestPriorityRange(taintedObjects, parsed);
      Range range = tainted.getRanges()[0];
      assertEquals(0, range.getStart());
      // unbound for non char sequences
      assertEquals(Integer.MAX_VALUE, range.getLength());
      assertEquals(sourceRange.getSource(), range.getSource());
    } else {
      assertNull(tainted);
    }
  }

  private static void assertTaintedUrl(TaintedObjects taintedObjects, Object url, String expected) {
    assertEquals(getStringFromTaintFormat(expected), url.toString());
    if (fromTaintFormat(expected) != null) {
      TaintedObject tainted = taintedObjects.get(url);
      assertEquals(expected, taintFormat(url.toString(), tainted.getRanges()));
    } else {
      assertNull(taintedObjects.get(url));
    }
  }

  /**
   * Calls the {@link URI} constructor matching the parameters of the test case.
   */
  private static URI newUri(String[] params) throws URISyntaxException {
    assertTrue(params.length == 1 || params.length == 7, () -> "Unexpected URI parameter count "
        + params.length);
    if (params.length == 1) {
      return new URI(params[0]);
    }
    return new URI(
        params[0],
        params[1],
        params[2],
        Integer.parseInt(params[3]),
        params[4],
        params[5],
        params[6]
    );
  }

  /**
   * Builds a URL from {@code format}, tainting it with the marked ranges.
   */
  private static URL taintedUrl(TaintedObjects taintedObjects, String format)
      throws MalformedURLException {
    URL url = new URL(getStringFromTaintFormat(format));
    Range[] ranges = fromTaintFormat(format);
    if (ranges != null) {
      taintedObjects.taint(url, ranges);
    }
    return url;
  }

  /**
   * Calls the {@link URL} constructor matching the parameters of the test case.
   */
  private static URL newUrl(List<Object> params) throws MalformedURLException {
    switch (params.size()) {
      case 1:
        return new URL((String) params.get(0));
      case 2:
        return new URL((URL) params.get(0), (String) params.get(1));
      case 4:
        return new URL(
            (String) params.get(0),
            (String) params.get(1),
            Integer.parseInt((String) params.get(2)),
            (String) params.get(3)
        );
      default:
        return fail("Unexpected URL parameter count " + params.size());
    }
  }
}
