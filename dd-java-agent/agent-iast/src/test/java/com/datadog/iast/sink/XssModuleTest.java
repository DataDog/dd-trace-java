package com.datadog.iast.sink;

import static com.datadog.iast.model.ModelTestHelper.vulnerabilityMark;
import static com.datadog.iast.taint.TaintUtils.addFromTaintFormat;
import static com.datadog.iast.taint.TaintUtils.taintFormat;
import static datadog.trace.api.iast.VulnerabilityMarks.NOT_MARKED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import com.datadog.iast.IastModuleImplJavaTestBase;
import com.datadog.iast.model.Evidence;
import com.datadog.iast.model.Location;
import com.datadog.iast.model.Source;
import com.datadog.iast.model.Vulnerability;
import com.datadog.iast.model.VulnerabilityType;
import com.datadog.iast.taint.Ranges;
import datadog.trace.api.iast.SourceTypes;
import datadog.trace.api.iast.sink.XssModule;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.tabletest.junit.TableTest;

class XssModuleTest extends IastModuleImplJavaTestBase {
  private XssModule module;

  @BeforeEach
  void setup() {
    module = new XssModuleImpl(dependencies);
  }

  @TableTest({
    "scenario           | value      | mark               | expected  ",
    "null value         |            | NOT_MARKED         |           ",
    "not tainted        | /var       | NOT_MARKED         |           ",
    "tainted            | /==>var<== | NOT_MARKED         | /==>var<==",
    "xss mark           | /==>var<== | XSS_MARK           |           ",
    "sql injection mark | /==>var<== | SQL_INJECTION_MARK | /==>var<=="
  })
  void moduleDetectsStringXss(String value, String mark, String expected)
      throws ReflectiveOperationException {
    // setup
    String param = mapTainted(value, vulnerabilityMark(mark));
    // when
    module.onXss(param);
    // then
    assertReportedEvidence(expected);
  }

  @TableTest({
    "scenario           | text | mark               | tainted | expected",
    "null buffer        |      | NOT_MARKED         | false   | false   ",
    "tainted            | test | NOT_MARKED         | true    | true    ",
    "xss mark           | test | XSS_MARK           | true    | false   ",
    "sql injection mark | test | SQL_INJECTION_MARK | true    | true    "
  })
  void moduleDetectsCharArrayXss(String text, String mark, boolean tainted, boolean expected)
      throws ReflectiveOperationException {
    // setup
    char[] buf = text == null ? null : text.toCharArray();
    if (tainted) {
      ctx
        .getTaintedObjects()
        .taint(buf, Ranges.forObject(new Source(SourceTypes.NONE, "", ""), vulnerabilityMark(mark)));
    }
    // when
    module.onXss(buf);
    // then
    if (expected) {
      ArgumentCaptor<Vulnerability> captor = ArgumentCaptor.forClass(Vulnerability.class);
      verify(reporter).report(any(), captor.capture());
      assertVulnerability(captor.getValue());
    } else {
      verify(reporter, never()).report(any(), any());
    }
  }

  @TableTest({
      "scenario                 | format     | array              | mark               | "
      + "expected                  ",
      "null format and args     |            |                    | NOT_MARKED         | "
      + "                          ",
      "not tainted              | /var       | [a, b]             | NOT_MARKED         | "
      + "                          ",
      "tainted format           | /==>var<== | [a, b]             | NOT_MARKED         | "
      + "/==>var<== a b            ",
      "null format              |            | [a, b]             | NOT_MARKED         | "
      + "                          ",
      "tainted arg and null arg | /var       | [==>a<==, null]    | NOT_MARKED         | "
      + "/var ==>a<==              ",
      "one tainted arg          | /var       | [==>a<==, b]       | NOT_MARKED         | "
      + "/var ==>a<== b            ",
      "tainted args             | /var       | [==>a<==, ==>b<==] | NOT_MARKED         | "
      + "/var ==>a<== ==>b<==      ",
      "tainted format and args  | /==>var<== | [==>a<==, ==>b<==] | NOT_MARKED         | "
      + "/==>var<== ==>a<== ==>b<==",
      "xss mark                 | /==>var<== | [a, b]             | XSS_MARK           | "
      + "                          ",
      "sql injection mark       | /==>var<== | [a, b]             | SQL_INJECTION_MARK | "
      + "/==>var<== a b            "
  })
  void moduleDetectsStringFormatAndArgsXss(
      String format,
      List<String> array,
      String mark,
      String expected
  ) throws ReflectiveOperationException {
    // setup
    String param = mapTainted(format, vulnerabilityMark(mark));
    // a null array yields no args
    List<String> list = new ArrayList<>();
    if (array != null) {
      for (String arg : withNulls(array)) {
        list.add(mapTainted(arg, vulnerabilityMark(mark)));
      }
    }
    // when
    module.onXss(param, list.toArray());
    // then
    assertReportedEvidence(expected);
  }

  @TableTest({
    "scenario           | value      | file | line | mark               | expected  ",
    "null value         |            | test | 3    | NOT_MARKED         |           ",
    "not tainted        | /var       | test | 3    | NOT_MARKED         |           ",
    "tainted            | /==>var<== | test | 3    | NOT_MARKED         | /==>var<==",
    "xss mark           | /==>var<== | test | 3    | XSS_MARK           |           ",
    "sql injection mark | /==>var<== | test | 3    | SQL_INJECTION_MARK | /==>var<==",
    "null file          | /==>var<== |      | 3    | SQL_INJECTION_MARK |           "
  })
  void moduleDetectsCharSequenceXssWithFileAndLine(
      String value,
      String file,
      int line,
      String mark,
      String expected
  ) throws ReflectiveOperationException {
    // setup
    String param = mapTainted(value, vulnerabilityMark(mark));
    // when
    module.onXss((CharSequence) param, file, line);
    // then
    assertReportedEvidence(expected);
  }

  @TableTest({
    "scenario           | value      | mark               | expected  ",
    "null value         |            | NOT_MARKED         |           ",
    "not tainted        | /var       | NOT_MARKED         |           ",
    "xss mark           | /==>var<== | XSS_MARK           |           ",
    "sql injection mark | /==>var<== | SQL_INJECTION_MARK | /==>var<=="
  })
  void iastModuleDetectsStringXssWithClassAndMethod(String value, String mark, String expected)
      throws ReflectiveOperationException {
    // setup
    String param = mapTainted(value, vulnerabilityMark(mark));
    String clazz = "class";
    String method = "method";
    // when
    module.onXss(param, clazz, method);
    // then
    assertReportedEvidence(expected);
  }

  @Test
  void classAndMethodNamesAreTruncatedWhenExceedingMaxLength() {
    // setup
    String param = mapTainted("/==>value<==", NOT_MARKED);
    String clazz = repeat('c', 600);
    String method = repeat('m', 600);
    // when
    module.onXss(param, clazz, method);
    // then
    Vulnerability vuln = capturedVulnerability();
    assertEvidence(vuln, "/==>value<==");
    Location location = vuln.getLocation();
    assertEquals(500, location.getPath().length());
    assertEquals(500, location.getMethod().length());
    assertEquals(clazz.substring(0, 500), location.getPath());
    assertEquals(method.substring(0, 500), location.getMethod());
  }

  @Test
  void fileNameIsTruncatedWhenExceedingMaxLength() {
    // setup
    String param = mapTainted("/==>value<==", NOT_MARKED);
    String file = repeat('f', 600);
    int line = 42;
    // when
    module.onXss((CharSequence) param, file, line);
    // then
    Vulnerability vuln = capturedVulnerability();
    assertEvidence(vuln, "/==>value<==");
    Location location = vuln.getLocation();
    assertEquals(500, location.getPath().length());
    assertEquals(line, location.getLine());
    assertEquals(file.substring(0, 500), location.getPath());
  }

  /**
   * Table list cells cannot hold nulls, so a {@code null} token stands for a null element.
   */
  private static List<String> withNulls(List<String> values) {
    List<String> result = new ArrayList<>(values.size());
    for (String value : values) {
      result.add("null".equals(value) ? null : value);
    }
    return result;
  }

  private static String repeat(char character, int count) {
    char[] chars = new char[count];
    Arrays.fill(chars, character);
    return new String(chars);
  }

  private Vulnerability capturedVulnerability() {
    ArgumentCaptor<Vulnerability> captor = ArgumentCaptor.forClass(Vulnerability.class);
    verify(reporter).report(any(), captor.capture());
    return captor.getValue();
  }

  private void assertReportedEvidence(String expected) {
    if (expected != null) {
      assertEvidence(capturedVulnerability(), expected);
    } else {
      verify(reporter, never()).report(any(), any());
    }
  }

  private String mapTainted(String value, int mark) {
    String result = addFromTaintFormat(ctx.getTaintedObjects(), value, mark);
    objectHolder.add(result);
    return result;
  }

  private static void assertVulnerability(Vulnerability vuln) {
    assertNotNull(vuln);
    assertEquals(VulnerabilityType.XSS, vuln.getType());
    assertNotNull(vuln.getLocation());
  }

  private static void assertEvidence(Vulnerability vuln, String expected) {
    assertVulnerability(vuln);
    Evidence evidence = vuln.getEvidence();
    assertNotNull(evidence);
    String formatted = taintFormat(evidence.getValue(), evidence.getRanges());
    assertEquals(expected, formatted);
  }
}
