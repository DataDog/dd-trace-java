package com.datadog.iast.sink;

import static com.datadog.iast.model.ModelTestHelper.vulnerabilityMark;
import static com.datadog.iast.taint.TaintUtils.addFromTaintFormat;
import static com.datadog.iast.taint.TaintUtils.taintFormat;
import static datadog.trace.api.iast.sink.SqlInjectionModule.DATABASE_PARAMETER;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import com.datadog.iast.IastModuleImplJavaTestBase;
import com.datadog.iast.model.Evidence;
import com.datadog.iast.model.Vulnerability;
import com.datadog.iast.model.VulnerabilityType;
import datadog.trace.api.iast.sink.SqlInjectionModule;
import org.junit.jupiter.api.BeforeEach;
import org.mockito.ArgumentCaptor;
import org.tabletest.junit.TableTest;

class SqlInjectionModuleTest extends IastModuleImplJavaTestBase {
  private SqlInjectionModule module;

  @BeforeEach
  void setup() {
    module = new SqlInjectionModuleImpl(dependencies);
  }

  @TableTest({
    "scenario                | queryString | mark                 | database | expected  ",
    "tainted, no database    | /==>var<==  | NOT_MARKED           |          | /==>var<==",
    "tainted, h2 database    | /==>var<==  | NOT_MARKED           | h2       | /==>var<==",
    "marked for another sink | /==>var<==  | XPATH_INJECTION_MARK |          | /==>var<=="
  })
  void jdbcReportsVulnerabilityIfStringIsTaintedAndNotMarkedAsSqli(
      String queryString,
      String mark,
      String database,
      String expected
  ) throws ReflectiveOperationException {
    // given
    String param = mapTainted(queryString, vulnerabilityMark(mark));
    // when
    onJdbcQuery(param, database);
    // then
    ArgumentCaptor<Vulnerability> captor = ArgumentCaptor.forClass(Vulnerability.class);
    verify(reporter).report(any(), captor.capture());
    assertEvidence(captor.getValue(), expected, database);
  }

  @TableTest({
    "scenario                     | queryString | mark               | database",
    "null query, no database      |             | NOT_MARKED         |         ",
    "not tainted, no database     | /var        | NOT_MARKED         |         ",
    "marked for sqli, no database | /==>var<==  | SQL_INJECTION_MARK |         ",
    "null query, h2 database      |             | NOT_MARKED         | h2      ",
    "not tainted, h2 database     | /var        | NOT_MARKED         | h2      ",
    "marked for sqli, h2 database | /==>var<==  | SQL_INJECTION_MARK | h2      "
  })
  void jdbcDoesNotReportIfStringIsNotTaintedOrIsMarkedForSqli(
      String queryString,
      String mark,
      String database
  ) throws ReflectiveOperationException {
    // given
    String param = mapTainted(queryString, vulnerabilityMark(mark));
    // when
    onJdbcQuery(param, database);
    // then
    verify(reporter, never()).report(any(), any());
  }

  private void onJdbcQuery(String param, String database) {
    if (database == null) {
      module.onJdbcQuery(param);
    } else {
      module.onJdbcQuery(param, database);
    }
  }

  private String mapTainted(String value, int mark) {
    String result = addFromTaintFormat(ctx.getTaintedObjects(), value, mark);
    objectHolder.add(result);
    return result;
  }

  private static void assertVulnerability(Vulnerability vuln) {
    assertNotNull(vuln);
    assertEquals(VulnerabilityType.SQL_INJECTION, vuln.getType());
    assertNotNull(vuln.getLocation());
  }

  private static void assertEvidence(Vulnerability vuln, String expected, String database) {
    assertVulnerability(vuln);
    Evidence evidence = vuln.getEvidence();
    assertNotNull(evidence);
    String formatted = taintFormat(evidence.getValue(), evidence.getRanges());
    assertEquals(expected, formatted);
    assertEquals(database, evidence.getContext().<String>get(DATABASE_PARAMETER));
  }
}
