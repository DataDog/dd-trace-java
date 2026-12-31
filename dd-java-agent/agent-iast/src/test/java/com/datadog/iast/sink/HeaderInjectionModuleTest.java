package com.datadog.iast.sink;

import static com.datadog.iast.model.ModelTestHelper.vulnerabilityMark;
import static com.datadog.iast.taint.TaintUtils.addFromTaintFormat;
import static com.datadog.iast.taint.TaintUtils.taintFormat;
import static datadog.trace.api.iast.SourceTypes.REQUEST_HEADER_NAME;
import static datadog.trace.api.iast.SourceTypes.REQUEST_HEADER_VALUE;
import static datadog.trace.api.iast.SourceTypes.REQUEST_PARAMETER_VALUE;
import static datadog.trace.api.iast.VulnerabilityMarks.NOT_MARKED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import com.datadog.iast.IastModuleImplJavaTestBase;
import com.datadog.iast.model.Evidence;
import com.datadog.iast.model.Range;
import com.datadog.iast.model.Source;
import com.datadog.iast.model.Vulnerability;
import com.datadog.iast.model.VulnerabilityType;
import com.datadog.iast.util.HttpHeader;
import datadog.trace.api.iast.sink.HeaderInjectionModule;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.tabletest.junit.TableTest;
import org.tabletest.junit.TypeConverter;

public class HeaderInjectionModuleTest extends IastModuleImplJavaTestBase {
  private HeaderInjectionModule module;

  @BeforeEach
  void setup() {
    module = new HeaderInjectionModuleImpl(dependencies);
  }

  @TableTest({
      "scenario                   | headerValue | mark                  | headerName | "
      + "expected              ",
      "tainted value              | /==>var<==  | NOT_MARKED            | headerName | "
      + "headerName: /==>var<==",
      "tainted, marked for XPath  | /==>var<==  | XPATH_INJECTION_MARK  | headerName | "
      + "headerName: /==>var<==",
      "untainted value            | var         | NOT_MARKED            | headerName |   "
      + "                    ",
      "tainted, marked for header | /==>var<==  | HEADER_INJECTION_MARK | headerName |   "
      + "                    "
  })
  void checkHeaderValueInjection(
      String headerValue,
      String mark,
      String headerName,
      String expected
  ) throws ReflectiveOperationException {
    // given
    String taintedHeaderValue = mapTainted(headerValue, mark);
    // when
    module.onHeader(headerName, taintedHeaderValue);
    // then
    if (expected != null) {
      assertEvidence(captureReportedVulnerability(), expected);
    } else {
      verify(reporter, never()).report(any(), any());
    }
  }

  @ParameterizedTest
  @EnumSource(
      value = HttpHeader.class,
      names = {
      "SEC_WEBSOCKET_LOCATION",
      "SEC_WEBSOCKET_ACCEPT",
      "UPGRADE",
      "CONNECTION",
      "LOCATION"
      }
  )
  void checkExcludedHeaders(HttpHeader header) {
    // when
    module.onHeader(header.name, "headerValue");
    // then
    verify(reporter, never()).report(any(), any(Vulnerability.class));
  }

  @TableTest({
      "scenario                                                  | header                "
      + "       | sources                                               | excluded",
      // exclude if sources coming only from headers
      "Access-Control-Allow-Origin from request parameter        | Access-Control-Allow-"
      + "Origin  | [requestParam]                                        | false   ",
      "Access-Control-Allow-Origin from parameter and header     | Access-Control-Allow-"
      + "Origin  | [requestParam, contentType]                           | false   ",
      "Access-Control-Allow-Origin from header only              | Access-Control-Allow-"
      + "Origin  | [contentType]                                         | true    ",
      // exclude if sources coming only from headers
      "Access-Control-Allow-Methods from request parameter       | Access-Control-Allow-"
      + "Methods | [requestParam]                                        | false   ",
      "Access-Control-Allow-Methods from parameter and header    | Access-Control-Allow-"
      + "Methods | [requestParam, contentType]                           | false   ",
      "Access-Control-Allow-Methods from header only             | Access-Control-Allow-"
      + "Methods | [contentType]                                         | true    ",
      // exclude if sources coming only from 'Cookie' headers
      "Set-Cookie from request parameter                         | Set-Cookie            "
      + "       | [requestParam]                                        | false   ",
      "Set-Cookie from parameter and header                      | Set-Cookie            "
      + "       | [requestParam, contentType]                           | false   ",
      "Set-Cookie from cookie only                               | Set-Cookie            "
      + "       | [cookie]                                              | true    ",
      // exclude if reflected from header with the same name
      "Reflected from another header                             | Reflected             "
      + "       | [contentType]                                         | false   ",
      "Reflected from another and same header                    | Reflected             "
      + "       | [contentType, requestHeader(Reflected)]               | false   ",
      "Reflected from same header only                           | Reflected             "
      + "       | [requestHeader(Reflected)]                            | true    ",
      // exclude if reflected from 'Cache-Control' header
      "Pragma from another header                                | Pragma                "
      + "       | [contentType]                                         | false   ",
      "Pragma from another header and Cache-Control              | Pragma                "
      + "       | [contentType, cacheControl]                           | false   ",
      "Pragma from Cache-Control only                            | Pragma                "
      + "       | [cacheControl]                                        | true    ",
      // exclude if reflected from 'Accept-Encoding' header
      "Transfer-Encoding from another header                     | Transfer-Encoding     "
      + "       | [contentType]                                         | false   ",
      "Transfer-Encoding from another header and Accept-Encoding | Transfer-Encoding     "
      + "       | [contentType, acceptEncoding]                         | false   ",
      "Transfer-Encoding from Accept-Encoding only               | Transfer-Encoding     "
      + "       | [acceptEncoding]                                      | true    ",
      // exclude if reflected from 'Accept-Encoding' header
      "Content-Encoding from another header                      | Content-Encoding      "
      + "       | [contentType]                                         | false   ",
      "Content-Encoding from another header and Accept-Encoding  | Content-Encoding      "
      + "       | [contentType, acceptEncoding]                         | false   ",
      "Content-Encoding from Accept-Encoding only                | Content-Encoding      "
      + "       | [acceptEncoding]                                      | true    ",
      // exclude if sources coming only from request header names
      "Vary from header value                                    | Vary                  "
      + "       | [contentType]                                         | false   ",
      "Vary from header value and header name                    | Vary                  "
      + "       | [contentType, headerName(Accept)]                     | false   ",
      "Vary from header names only                               | Vary                  "
      + "       | [headerName(Content-Type), headerName(Authorization)] | true    "
  })
  void checkExclusion(String header, List<Range> sources, boolean excluded) {
    // given
    String headerValue = "headerValue";
    ctx.getTaintedObjects().taint(headerValue, sources.toArray(new Range[0]));
    // when
    module.onHeader(header, headerValue);
    // then
    if (excluded) {
      verifyNoInteractions(reporter);
    } else {
      assertVulnerability(captureReportedVulnerability(), VulnerabilityType.HEADER_INJECTION);
    }
  }

  /**
   * Converts a source cell such as {@code requestParam}, {@code contentType} or {@code
   * headerName(Accept)} to a tainted {@link Range} covering the source value.
   */
  @TypeConverter
  public static Range toRange(String cell) {
    int argStart = cell.indexOf('(');
    String kind = argStart < 0 ? cell : cell.substring(0, argStart);
    String arg = null;
    if (argStart >= 0) {
      assertTrue(cell.endsWith(")"), cell);
      arg = cell.substring(argStart + 1, cell.length() - 1);
    }
    switch (kind) {
      case "headerName":
        return source(REQUEST_HEADER_NAME, arg, arg);
      case "cookie":
        return source(REQUEST_HEADER_VALUE, "Cookie", "p=value");
      case "requestParam":
        return source(REQUEST_PARAMETER_VALUE, "p", "value");
      case "acceptEncoding":
        return requestHeader("Accept-Encoding", "gzip");
      case "cacheControl":
        return requestHeader("Cache-Control", "no-cache");
      case "contentType":
        return requestHeader("Content-Type", "text/html");
      case "requestHeader":
        return requestHeader(arg, "value");
      default:
        return fail("Unknown source: " + cell);
    }
  }

  private static Range requestHeader(String name, String value) {
    return source(REQUEST_HEADER_VALUE, name, value);
  }

  private static Range source(byte origin, String name, String value) {
    return new Range(0, value.length(), new Source(origin, name, value), NOT_MARKED);
  }

  private String mapTainted(String value, String markName) throws ReflectiveOperationException {
    int mark = vulnerabilityMark(markName);
    String result = addFromTaintFormat(ctx.getTaintedObjects(), value, mark);
    objectHolder.add(result);
    return result;
  }

  private Vulnerability captureReportedVulnerability() {
    ArgumentCaptor<Vulnerability> captor = ArgumentCaptor.forClass(Vulnerability.class);
    verify(reporter).report(any(), captor.capture());
    return captor.getValue();
  }

  private static void assertVulnerability(Vulnerability vuln, VulnerabilityType type) {
    assertNotNull(vuln);
    assertEquals(type, vuln.getType());
    assertNotNull(vuln.getLocation());
  }

  private static void assertEvidence(Vulnerability vuln, String expected) {
    assertVulnerability(vuln, VulnerabilityType.HEADER_INJECTION);
    Evidence evidence = vuln.getEvidence();
    assertNotNull(evidence);
    String formatted = taintFormat(evidence.getValue(), evidence.getRanges());
    assertEquals(expected, formatted);
  }
}
