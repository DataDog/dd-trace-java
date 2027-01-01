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
import datadog.trace.api.iast.sink.CommandInjectionModule;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.mockito.ArgumentCaptor;
import org.tabletest.junit.TableTest;

class CommandInjectionModuleTest extends IastModuleImplJavaTestBase {
  private CommandInjectionModule module;

  @BeforeEach
  void setup() {
    module = new CommandInjectionModuleImpl(dependencies);
  }

  @TableTest({
      "scenario                              | command                | mark             "
      + "      | expected           ",
      "no command                            |                        | NOT_MARKED       "
      + "      |                    ",
      "empty command                         | []                     | NOT_MARKED       "
      + "      |                    ",
      "untainted command                     | [ls, -lah]             | NOT_MARKED       "
      + "      |                    ",
      "tainted executable                    | [==>ls<==, -lah]       | NOT_MARKED       "
      + "      | ==>ls<== -lah      ",
      "tainted executable and argument       | [==>ls<==, ==>-lah<==] | NOT_MARKED       "
      + "      | ==>ls<== ==>-lah<==",
      "tainted, marked for command injection | [==>ls<==, ==>-lah<==] | COMMAND_"
      + "INJECTION_MARK |                    ",
      "tainted, marked for SQL injection     | [==>ls<==, ==>-lah<==] | SQL_INJECTION_"
      + "MARK     | ==>ls<== ==>-lah<=="
  })
  void iastModuleDetectCommandInjectionOnProcessBuilderStart(
      List<String> command,
      String mark,
      String expected
  ) throws ReflectiveOperationException {
    // setup
    List<String> cmd = mapTaintedArray(command, mark);

    assertReportedOnlyWithActiveSpan(() -> module.onProcessBuilderStart(cmd), expected);
  }

  @TableTest({
      "scenario                              | command                | mark             "
      + "      | expected           ",
      "no command                            |                        | NOT_MARKED       "
      + "      |                    ",
      "empty command                         | []                     | NOT_MARKED       "
      + "      |                    ",
      "untainted command                     | [ls, -lah]             | NOT_MARKED       "
      + "      |                    ",
      "tainted executable                    | [==>ls<==, -lah]       | NOT_MARKED       "
      + "      | ==>ls<== -lah      ",
      "tainted executable and argument       | [==>ls<==, ==>-lah<==] | NOT_MARKED       "
      + "      | ==>ls<== ==>-lah<==",
      "tainted, marked for command injection | [==>ls<==, ==>-lah<==] | COMMAND_"
      + "INJECTION_MARK |                    ",
      "tainted, marked for SQL injection     | [==>ls<==, ==>-lah<==] | SQL_INJECTION_"
      + "MARK     | ==>ls<== ==>-lah<=="
  })
  void iastModuleDetectCommandInjectionOnRuntimeExec(
      List<String> command,
      String mark,
      String expected
  ) throws ReflectiveOperationException {
    // setup
    String[] cmd = toArray(mapTaintedArray(command, mark));

    assertReportedOnlyWithActiveSpan(() -> module.onRuntimeExec(cmd), expected);
  }

  @TableTest({
      "scenario                              | command          | env                    "
      + "                                     | mark                   | expected          "
      + "                                                    ",
      "no command, no env                    |                  |                        "
      + "                                     | NOT_MARKED             |                   "
      + "                                                    ",
      "untainted command, no env             | [ls, -lah]       |                        "
      + "                                     | NOT_MARKED             |                   "
      + "                                                    ",
      "untainted command, empty env          | [ls, -lah]       | []                     "
      + "                                     | NOT_MARKED             |                   "
      + "                                                    ",
      "untainted command and env             | [ls, -lah]       | [HAS_"
      + "VULNERABILITY=false, JAVA_HOME=/home/java]             | NOT_MARKED             | "
      + "                                                                      ",
      "one tainted env value                 | [ls, -lah]       | [HAS_"
      + "VULNERABILITY=false, JAVA_HOME===>/home/java<==]       | NOT_MARKED             | "
      + "HAS_VULNERABILITY=false JAVA_HOME===>/home/java<== ls -lah            ",
      "all env values tainted                | [ls, -lah]       | [HAS_"
      + "VULNERABILITY===>false<==, JAVA_HOME===>/home/java<==] | NOT_MARKED             | "
      + "HAS_VULNERABILITY===>false<== JAVA_HOME===>/home/java<== ls -lah      ",
      "tainted env and executable            | [==>ls<==, -lah] | [HAS_"
      + "VULNERABILITY===>false<==, JAVA_HOME===>/home/java<==] | NOT_MARKED             | "
      + "HAS_VULNERABILITY===>false<== JAVA_HOME===>/home/java<== ==>ls<== -lah",
      "tainted, marked for command injection | [==>ls<==, -lah] | [HAS_"
      + "VULNERABILITY===>false<==, JAVA_HOME===>/home/java<==] | COMMAND_INJECTION_MARK | "
      + "                                                                      ",
      "tainted, marked for SQL injection     | [==>ls<==, -lah] | [HAS_"
      + "VULNERABILITY===>false<==, JAVA_HOME===>/home/java<==] | SQL_INJECTION_MARK     | "
      + "HAS_VULNERABILITY===>false<== JAVA_HOME===>/home/java<== ==>ls<== -lah"
  })
  void iastModuleDetectCommandInjectionOnRuntimeExecWithEnv(
      List<String> command,
      List<String> env,
      String mark,
      String expected
  ) throws ReflectiveOperationException {
    // setup
    String[] cmd = toArray(mapTaintedArray(command, mark));
    String[] environment = toArray(mapTaintedArray(env, mark));

    assertReportedOnlyWithActiveSpan(() -> module.onRuntimeExec(environment, cmd), expected);
  }

  /**
   * Runs {@code action} with an active span and checks the reported vulnerability, then runs it
   * again without an active span and checks nothing is reported.
   */
  private void assertReportedOnlyWithActiveSpan(Runnable action, String expected) {
    // when
    action.run();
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
    action.run();
    // then
    verify(reporter, never()).report(any(), any());
  }

  /**
   * Mirrors Groovy's {@code null.collect {}}, which yields an empty list for a null input.
   */
  private List<String> mapTaintedArray(List<String> array, String markName)
      throws ReflectiveOperationException {
    int mark = vulnerabilityMark(markName);
    List<String> result = new ArrayList<>();
    if (array == null) {
      return result;
    }
    for (String value : array) {
      String item = addFromTaintFormat(ctx.getTaintedObjects(), value, mark);
      objectHolder.add(item);
      result.add(item);
    }
    return result;
  }

  private static String[] toArray(List<String> list) {
    return list.toArray(new String[0]);
  }

  private static void assertVulnerability(Vulnerability vuln, String expected) {
    assertNotNull(vuln);
    assertEquals(VulnerabilityType.COMMAND_INJECTION, vuln.getType());
    assertNotNull(vuln.getLocation());
    Evidence evidence = vuln.getEvidence();
    assertNotNull(evidence);
    String formatted = taintFormat(evidence.getValue(), evidence.getRanges());
    assertEquals(expected, formatted);
  }
}
