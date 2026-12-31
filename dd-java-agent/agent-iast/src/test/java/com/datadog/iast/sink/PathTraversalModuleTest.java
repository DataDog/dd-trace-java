package com.datadog.iast.sink;

import static com.datadog.iast.model.ModelTestHelper.vulnerabilityMark;
import static com.datadog.iast.taint.TaintUtils.addFromTaintFormat;
import static com.datadog.iast.taint.TaintUtils.fromTaintFormat;
import static com.datadog.iast.taint.TaintUtils.getStringFromTaintFormat;
import static com.datadog.iast.taint.TaintUtils.taintFormat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import com.datadog.iast.IastModuleImplJavaTestBase;
import com.datadog.iast.model.Evidence;
import com.datadog.iast.model.Range;
import com.datadog.iast.model.Vulnerability;
import com.datadog.iast.model.VulnerabilityType;
import datadog.trace.api.iast.sink.PathTraversalModule;
import java.io.File;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.mockito.ArgumentCaptor;
import org.tabletest.junit.TableTest;

/**
 * In expected values, {@code $SP} stands for {@link File#separatorChar}.
 */
class PathTraversalModuleTest extends IastModuleImplJavaTestBase {
  private static final String SP = String.valueOf(File.separatorChar);
  private PathTraversalModule module;

  @BeforeEach
  void setup() {
    module = new PathTraversalModuleImpl(dependencies);
  }

  @TableTest({
    "scenario                  | path       | mark                | expected  ",
    "untainted                 | /var       | NOT_MARKED          |           ",
    "tainted                   | /==>var<== | NOT_MARKED          | /==>var<==",
    "marked for path traversal | /==>var<== | PATH_TRAVERSAL_MARK |           ",
    "marked for SQL injection  | /==>var<== | SQL_INJECTION_MARK  | /==>var<=="
  })
  void iastModuleDetectsPathTraversalWithStringPath(String path, String mark, String expected)
      throws ReflectiveOperationException {
    // setup
    String param = mapTainted(path, vulnerabilityMark(mark));
    // when
    module.onPathTraversal(param);
    // then
    assertReported(expected);
  }

  @TableTest({
    "scenario                  | path       | mark                | expected  ",
    "untainted                 | /var       | NOT_MARKED          |           ",
    "tainted                   | /==>var<== | NOT_MARKED          | /==>var<==",
    "marked for path traversal | /==>var<== | PATH_TRAVERSAL_MARK |           ",
    "marked for SQL injection  | /==>var<== | SQL_INJECTION_MARK  | /==>var<=="
  })
  void iastModuleDetectsPathTraversalWithUri(String path, String mark, String expected)
      throws ReflectiveOperationException,
      URISyntaxException {
    // setup
    URI param = mapTaintedUri(path, vulnerabilityMark(mark));
    // when
    module.onPathTraversal(param);
    // then
    assertReported(expected);
  }

  @TableTest({
      "scenario                  | first      | rest      | mark                | "
      + "expected              ",
      "untainted                 | /var       | log       | NOT_MARKED          |        "
      + "               ",
      "null parent               |            | log       | NOT_MARKED          |        "
      + "               ",
      "tainted child             | /var       | ==>log<== | NOT_MARKED          | "
      + "/var$SP==>log<==      ",
      "tainted parent and child  | /==>var<== | ==>log<== | NOT_MARKED          | "
      + "/==>var<==$SP==>log<==",
      "tainted parent            | /==>var<== | log       | NOT_MARKED          | "
      + "/==>var<==$SPlog      ",
      "marked for path traversal | /==>var<== | ==>log<== | PATH_TRAVERSAL_MARK |        "
      + "               ",
      "marked for SQL injection  | /==>var<== | ==>log<== | SQL_INJECTION_MARK  | "
      + "/==>var<==$SP==>log<=="
  })
  void iastModuleDetectsPathTraversalWithParentAndChild(
      String first,
      String rest,
      String mark,
      String expected
  ) throws ReflectiveOperationException {
    // setup
    int markValue = vulnerabilityMark(mark);
    String parent = mapTainted(first, markValue);
    String children = mapTainted(rest, markValue);
    // when
    module.onPathTraversal(parent, children);
    // then
    assertReported(expected);
  }

  // in rest, 'null' stands for a null element
  @TableTest({
      "scenario                   | first      | rest                        | mark      "
      + "          | expected                               ",
      "no children                | /var       | []                          | NOT_"
      + "MARKED          |                                        ",
      "untainted                  | /var       | [log, log.log]              | NOT_"
      + "MARKED          |                                        ",
      "tainted child, null child  | /var       | [==>log<==, null, test.log] | NOT_"
      + "MARKED          | /var$SP==>log<==$SPtest.log            ",
      "tainted child              | /var       | [==>log<==, test.log]       | NOT_"
      + "MARKED          | /var$SP==>log<==$SPtest.log            ",
      "tainted first and child    | /==>var<== | [==>log<==, test.log]       | NOT_"
      + "MARKED          | /==>var<==$SP==>log<==$SPtest.log      ",
      "tainted first and children | /==>var<== | [==>log<==, ==>test<==.log] | NOT_"
      + "MARKED          | /==>var<==$SP==>log<==$SP==>test<==.log",
      "marked for path traversal  | /==>var<== | [==>log<==, ==>test<==.log] | PATH_"
      + "TRAVERSAL_MARK |                                        ",
      "marked for SQL injection   | /==>var<== | [==>log<==, ==>test<==.log] | SQL_"
      + "INJECTION_MARK  | /==>var<==$SP==>log<==$SP==>test<==.log"
  })
  void iastModuleDetectsPathTraversalWithFirstAndMore(
      String first,
      List<String> rest,
      String mark,
      String expected
  ) throws ReflectiveOperationException {
    // setup
    int markValue = vulnerabilityMark(mark);
    String parent = mapTainted(first, markValue);
    String[] children = mapTaintedArray(rest, markValue);
    // when
    module.onPathTraversal(parent, children);
    // then
    assertReported(expected);
  }

  @TableTest({
      "scenario                  | first | rest          | mark                | "
      + "expected              ",
      "null parent               |       | log           | NOT_MARKED          |         "
      + "              ",
      "untainted                 | /var  | log           | NOT_MARKED          |         "
      + "              ",
      "null parent, tainted      |       | ==>log<==.txt | NOT_MARKED          | "
      + "==>log<==.txt         ",
      "tainted child             | /var  | ==>log<==.txt | NOT_MARKED          | "
      + "$SPvar$SP==>log<==.txt",
      "marked for path traversal | /var  | ==>log<==.txt | PATH_TRAVERSAL_MARK |         "
      + "              ",
      "marked for SQL injection  | /var  | ==>log<==.txt | SQL_INJECTION_MARK  | "
      + "$SPvar$SP==>log<==.txt"
  })
  void iastModuleDetectsPathTraversalWithFile(
      String first,
      String rest,
      String mark,
      String expected
  ) throws ReflectiveOperationException {
    // setup
    File parent = first == null ? null : new File(first);
    String children = mapTainted(rest, vulnerabilityMark(mark));
    // when
    module.onPathTraversal(parent, children);
    // then
    assertReported(expected);
  }

  private void assertReported(String expected) {
    if (expected != null) {
      ArgumentCaptor<Vulnerability> captor = ArgumentCaptor.forClass(Vulnerability.class);
      verify(reporter).report(any(), captor.capture());
      assertVulnerability(captor.getValue(), expected.replace("$SP", SP));
    } else {
      verify(reporter, never()).report(any(), any());
    }
  }

  private String[] mapTaintedArray(List<String> items, int mark) {
    String[] result = new String[items.size()];
    for (int i = 0; i < result.length; i++) {
      String item = items.get(i);
      result[i] = "null".equals(item) ? null : mapTainted(item, mark);
    }
    return result;
  }

  private String mapTainted(String value, int mark) {
    String result = addFromTaintFormat(ctx.getTaintedObjects(), value, mark);
    objectHolder.add(result);
    return result;
  }

  private URI mapTaintedUri(String value, int mark) throws URISyntaxException {
    Range[] ranges = fromTaintFormat(value, mark);
    if (ranges == null || ranges.length == 0) {
      return new URI(value);
    }
    URI result = new URI(getStringFromTaintFormat(value));
    ctx.getTaintedObjects().taint(result, ranges);
    objectHolder.add(result);
    return result;
  }

  private static void assertVulnerability(Vulnerability vuln, String expected) {
    assertNotNull(vuln);
    assertEquals(VulnerabilityType.PATH_TRAVERSAL, vuln.getType());
    assertNotNull(vuln.getLocation());
    Evidence evidence = vuln.getEvidence();
    assertNotNull(evidence);
    String formatted = taintFormat(evidence.getValue(), evidence.getRanges());
    assertEquals(expected, formatted);
  }
}
