package com.datadog.iast.sink;

import static com.datadog.iast.model.ModelTestHelper.vulnerabilityMark;
import static com.datadog.iast.taint.TaintUtils.addFromTaintFormat;
import static com.datadog.iast.taint.TaintUtils.taintFormat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import com.datadog.iast.IastModuleImplJavaTestBase;
import com.datadog.iast.model.Evidence;
import com.datadog.iast.model.Vulnerability;
import com.datadog.iast.model.VulnerabilityType;
import datadog.trace.api.iast.sink.ReflectionInjectionModule;
import org.junit.jupiter.api.BeforeEach;
import org.mockito.ArgumentCaptor;
import org.tabletest.junit.TableTest;

class ReflectionInjectionModuleTest extends IastModuleImplJavaTestBase {
  private ReflectionInjectionModule module;

  @BeforeEach
  void setup() {
    module = new ReflectionInjectionModuleImpl(dependencies);
  }

  @TableTest({
    "scenario                      | value      | mark                      | expected  ",
    "null value                    |            | NOT_MARKED                |           ",
    "not tainted                   | /var       | NOT_MARKED                |           ",
    "tainted                       | /==>var<== | NOT_MARKED                | /==>var<==",
    "reflection injection mark     | /==>var<== | REFLECTION_INJECTION_MARK |           ",
    "sql injection mark            | /==>var<== | SQL_INJECTION_MARK        | /==>var<==",
    "reflection injection mark bis | /==>var<== | REFLECTION_INJECTION_MARK |           "
  })
  void iastModuleDetectsReflectionInjectionOnClassName(String value, String mark, String expected)
      throws ReflectiveOperationException {
    // setup
    String tainted = mapTainted(value, vulnerabilityMark(mark));
    // when
    module.onClassName(tainted);
    // then
    assertReported(expected);
  }

  @TableTest({
      "scenario                  | value           | parameterTypes         | mark       "
      + "               | expected                                                         "
      + "          ",
      "null value                |                 |                        | NOT_MARKED "
      + "               |                                                                  "
      + "          ",
      "not tainted               | /contains       | [CharSequence]         | NOT_MARKED "
      + "               |                                                                  "
      + "          ",
      "tainted                   | /==>contains<== | [CharSequence]         | NOT_MARKED "
      + "               | 'java.lang.String#/==>contains<==(java.lang.CharSequence)'       "
      + "          ",
      "reflection injection mark | /==>contains<== | [CharSequence]         | REFLECTION_"
      + "INJECTION_MARK |                                                                  "
      + "          ",
      "sql injection mark        | /==>contains<== | [CharSequence]         | SQL_"
      + "INJECTION_MARK        | 'java.lang.String#/==>contains<==(java.lang.CharSequence)"
      + "'                 ",
      "no parameter types        | /==>isEmpty<==  |                        | NOT_MARKED "
      + "               | 'java.lang.String#/==>isEmpty<==()'                              "
      + "          ",
      "unknown parameter type    | /==>fake<==     | [String, null, String] | NOT_MARKED "
      + "               | 'java.lang.String#/==>fake<==(java.lang.String, UNKNOWN, java."
      + "lang.String)'"
  })
  void iastModuleDetectsReflectionInjectionOnMethodName(
      String value,
      String[] parameterTypes,
      String mark,
      String expected
  ) throws ReflectiveOperationException {
    // setup
    String tainted = mapTainted(value, vulnerabilityMark(mark));
    // when
    module.onMethodName(String.class, tainted, toClasses(parameterTypes));
    // then
    assertReported(expected);
  }

  @TableTest({
      "scenario                  | value      | mark                      | expected     "
      + "                ",
      "null value                |            | NOT_MARKED                |              "
      + "                ",
      "not tainted               | /var       | NOT_MARKED                |              "
      + "                ",
      "tainted                   | /==>var<== | NOT_MARKED                | 'java.lang."
      + "String#/==>var<=='",
      "reflection injection mark | /==>var<== | REFLECTION_INJECTION_MARK |              "
      + "                ",
      "sql injection mark        | /==>var<== | SQL_INJECTION_MARK        | 'java.lang."
      + "String#/==>var<=='"
  })
  void iastModuleDetectsReflectionInjectionOnFieldName(String value, String mark, String expected)
      throws ReflectiveOperationException {
    // setup
    String tainted = mapTainted(value, vulnerabilityMark(mark));
    // when
    module.onFieldName(String.class, tainted);
    // then
    assertReported(expected);
  }

  /**
   * Maps short class names to classes; {@code null} stands for an unknown parameter type.
   */
  private static Class<?>[] toClasses(String[] names) {
    if (names == null) {
      return null;
    }
    Class<?>[] classes = new Class<?>[names.length];
    for (int index = 0; index < names.length; index++) {
      classes[index] = toClass(names[index]);
    }
    return classes;
  }

  private static Class<?> toClass(String name) {
    switch (name) {
      case "null":
        return null;
      case "String":
        return String.class;
      case "CharSequence":
        return CharSequence.class;
      default:
        throw new IllegalArgumentException("Unknown class: " + name);
    }
  }

  private void assertReported(String expected) {
    if (expected != null) {
      ArgumentCaptor<Vulnerability> captor = ArgumentCaptor.forClass(Vulnerability.class);
      verify(reporter).report(any(), captor.capture());
      assertVulnerability(captor.getValue(), expected);
    } else {
      verify(reporter, never()).report(any(), any());
    }
  }

  private String mapTainted(String value, int mark) {
    String result = addFromTaintFormat(ctx.getTaintedObjects(), value, mark);
    objectHolder.add(result);
    return result;
  }

  private static void assertVulnerability(Vulnerability vuln, String expected) {
    assertNotNull(vuln);
    assertEquals(VulnerabilityType.REFLECTION_INJECTION, vuln.getType());
    assertNotNull(vuln.getLocation());
    Evidence evidence = vuln.getEvidence();
    assertNotNull(evidence);
    String formatted = taintFormat(evidence.getValue(), evidence.getRanges());
    assertEquals(expected, formatted);
  }
}
