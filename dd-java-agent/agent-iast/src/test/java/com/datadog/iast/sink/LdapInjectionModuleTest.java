package com.datadog.iast.sink;

import static com.datadog.iast.model.ModelTestHelper.vulnerabilityMark;
import static com.datadog.iast.taint.TaintUtils.addFromTaintFormat;
import static com.datadog.iast.taint.TaintUtils.taintFormat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import com.datadog.iast.IastModuleImplJavaTestBase;
import com.datadog.iast.model.Evidence;
import com.datadog.iast.model.Vulnerability;
import com.datadog.iast.model.VulnerabilityType;
import datadog.trace.api.iast.sink.LdapInjectionModule;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.mockito.ArgumentCaptor;
import org.tabletest.junit.TableTest;

class LdapInjectionModuleTest extends IastModuleImplJavaTestBase {
  private LdapInjectionModule module;

  @BeforeEach
  void setup() {
    module = new LdapInjectionModuleImpl(dependencies);
  }

  // in args, 'null' stands for a null element and '23L' for the Long 23
  @TableTest({
      "scenario                     | name       | filter                                "
      + " | args               | mark                | expected                            "
      + "                             ",
      "marked for LDAP injection    | na==>m<==e | '(&(==>uid<==={0})(userPassword={1}))"
      + "' | [a==>r<==g1, arg2] | LDAP_INJECTION_MARK |                                    "
      + "                              ",
      "empty values                 | ''         | ''                                    "
      + " | []                 | NOT_MARKED          |                                     "
      + "                             ",
      "untainted values             | name       | '(&(uid={0})(userPassword={1}))'      "
      + " | [arg1, arg2]       | NOT_MARKED          |                                     "
      + "                             ",
      "null name                    |            | '(&(uid={0})(userPassword={1}))'      "
      + " | [arg1, arg2]       | NOT_MARKED          |                                     "
      + "                             ",
      "null filter                  | name       |                                       "
      + " | [arg1, arg2]       | NOT_MARKED          |                                     "
      + "                             ",
      "null args                    | name       | '(&(uid=arg1)(userPassword=arg2))'    "
      + " |                    | NOT_MARKED          |                                     "
      + "                             ",
      "null arg element             | name       | '(&(uid={0})(userPassword={1}))'      "
      + " | [arg1, null]       | NOT_MARKED          |                                     "
      + "                             ",
      "fully tainted name           | ==>name<== | '(&(uid={0})(userPassword={1}))'      "
      + " | [arg1, arg2]       | NOT_MARKED          | '==>name<== (&(uid={0})"
      + "(userPassword={1})) arg1 arg2'            ",
      "partially tainted name       | na==>m<==e | '(&(uid={0})(userPassword={1}))'      "
      + " | [arg1, arg2]       | NOT_MARKED          | 'na==>m<==e (&(uid={0})"
      + "(userPassword={1})) arg1 arg2'            ",
      "tainted name and filter      | na==>m<==e | '(&(==>uid<==={0})(userPassword={1}))"
      + "' | [arg1, arg2]       | NOT_MARKED          | 'na==>m<==e (&(==>uid<==={0})"
      + "(userPassword={1})) arg1 arg2'      ",
      "tainted name, filter and arg | na==>m<==e | '(&(==>uid<==={0})(userPassword={1}))"
      + "' | [a==>r<==g1, arg2] | NOT_MARKED          | 'na==>m<==e (&(==>uid<==={0})"
      + "(userPassword={1})) a==>r<==g1 arg2'",
      "non-string arg               | na==>m<==e | '(&(==>uid<==={0})(userPassword={1}))"
      + "' | [23L, a==>r<==g2]  | NOT_MARKED          | 'na==>m<==e (&(==>uid<==={0})"
      + "(userPassword={1})) 23 a==>r<==g2'  ",
      "non-string and null args     | na==>m<==e | '(&(==>uid<==={0})(userPassword={1}))"
      + "' | [23L, null]        | NOT_MARKED          | 'na==>m<==e (&(==>uid<==={0})"
      + "(userPassword={1})) 23'             ",
      "marked for SQL injection     | na==>m<==e | '(&(==>uid<==={0})(userPassword={1}))"
      + "' | [a==>r<==g1, arg2] | SQL_INJECTION_MARK  | 'na==>m<==e (&(==>uid<==={0})"
      + "(userPassword={1})) a==>r<==g1 arg2'"
  })
  void iastModuleDetectLdapInjectionOnSearch(
      String name,
      String filter,
      List<String> args,
      String mark,
      String expected
  ) throws ReflectiveOperationException {
    // setup
    int markValue = vulnerabilityMark(mark);
    String taintedName = addFromTaintFormat(ctx.getTaintedObjects(), name, markValue);
    objectHolder.add(taintedName);
    String taintedFilter = addFromTaintFormat(ctx.getTaintedObjects(), filter, markValue);
    objectHolder.add(taintedFilter);
    Object[] mappedArgs = mapTaintedElements(args, markValue);
    // when
    module.onDirContextSearch(taintedName, taintedFilter, mappedArgs);
    // then
    if (expected != null) {
      ArgumentCaptor<Vulnerability> captor = ArgumentCaptor.forClass(Vulnerability.class);
      verify(reporter).report(any(), captor.capture());
      assertVulnerability(captor.getValue(), expected);
    } else {
      verify(reporter, never()).report(any(), any());
    }
    // when
    clearInvocations(reporter);
    when(tracer.activeSpan()).thenReturn(null);
    module.onDirContextSearch(taintedName, taintedFilter, mappedArgs);
    // then
    verify(reporter, never()).report(any(), any());
  }

  /**
   * Mirrors Groovy's {@code null.collect {}}, which yields an empty list for a null input.
   */
  private Object[] mapTaintedElements(List<String> elements, int mark) {
    if (elements == null) {
      return new Object[0];
    }
    Object[] result = new Object[elements.size()];
    for (int i = 0; i < result.length; i++) {
      String element = elements.get(i);
      if ("null".equals(element)) {
        result[i] = null;
      } else if ("23L".equals(element)) {
        result[i] = 23L;
      } else {
        String item = addFromTaintFormat(ctx.getTaintedObjects(), element, mark);
        objectHolder.add(item);
        result[i] = item;
      }
    }
    return result;
  }

  private static void assertVulnerability(Vulnerability vuln, String expected) {
    assertNotNull(vuln);
    assertEquals(VulnerabilityType.LDAP_INJECTION, vuln.getType());
    assertNotNull(vuln.getLocation());
    Evidence evidence = vuln.getEvidence();
    assertNotNull(evidence);
    String formatted = taintFormat(evidence.getValue(), evidence.getRanges());
    assertEquals(expected, formatted);
  }
}
