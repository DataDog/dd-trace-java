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
import datadog.trace.api.iast.sink.XPathInjectionModule;
import org.junit.jupiter.api.BeforeEach;
import org.mockito.ArgumentCaptor;
import org.tabletest.junit.TableTest;

class XPathInjectionModuleTest extends IastModuleImplJavaTestBase {

  private XPathInjectionModule module;

  @BeforeEach
  void setup() {
    module = new XPathInjectionModuleImpl(dependencies);
  }

  @TableTest({
    "scenario           | expression | mark                 | expected  ",
    "null expression    |            | NOT_MARKED           |           ",
    "not tainted        | /var       | NOT_MARKED           |           ",
    "tainted            | /==>var<== | NOT_MARKED           | /==>var<==",
    "xpath mark         | /==>var<== | XPATH_INJECTION_MARK |           ",
    "sql injection mark | /==>var<== | SQL_INJECTION_MARK   | /==>var<=="
  })
  void moduleDetectsStringExpression(String expression, String mark, String expected)
      throws ReflectiveOperationException {
    // setup
    String param = mapTainted(expression, vulnerabilityMark(mark));

    // when
    module.onExpression(param);

    // then
    if (expected != null) {
      ArgumentCaptor<Vulnerability> captor = ArgumentCaptor.forClass(Vulnerability.class);
      verify(reporter).report(any(), captor.capture());
      assertEvidence(captor.getValue(), expected);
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
    assertEquals(VulnerabilityType.XPATH_INJECTION, vuln.getType());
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
