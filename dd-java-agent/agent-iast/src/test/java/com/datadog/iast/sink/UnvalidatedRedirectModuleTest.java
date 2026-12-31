package com.datadog.iast.sink;

import static com.datadog.iast.taint.TaintUtils.addFromTaintFormat;
import static com.datadog.iast.taint.TaintUtils.taintFormat;
import static datadog.trace.api.iast.SourceTypes.REQUEST_HEADER_VALUE;
import static datadog.trace.api.iast.SourceTypes.REQUEST_PARAMETER_NAME;
import static datadog.trace.api.iast.VulnerabilityMarks.NOT_MARKED;
import static datadog.trace.api.iast.VulnerabilityMarks.UNVALIDATED_REDIRECT_MARK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import com.datadog.iast.IastModuleImplJavaTestBase;
import com.datadog.iast.model.Evidence;
import com.datadog.iast.model.Range;
import com.datadog.iast.model.Source;
import com.datadog.iast.model.Vulnerability;
import com.datadog.iast.model.VulnerabilityType;
import com.datadog.iast.taint.Ranges;
import datadog.trace.api.iast.SourceTypes;
import datadog.trace.api.iast.sink.UnvalidatedRedirectModule;
import java.net.URI;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.tabletest.junit.TableTest;
import org.tabletest.junit.TypeConverter;

// public so that TableTest discovers the @TypeConverter method
public class UnvalidatedRedirectModuleTest extends IastModuleImplJavaTestBase {
  private UnvalidatedRedirectModule module;

  @BeforeEach
  void setup() {
    module = new UnvalidatedRedirectModuleImpl(dependencies);
  }

  @TableTest({
    "scenario    | value      | expected  ",
    "null value  |            |           ",
    "not tainted | /var       |           ",
    "tainted     | /==>var<== | /==>var<=="
  })
  void iastModuleDetectsStringRedirect(String value, String expected) {
    // setup
    String param = mapTainted(value);
    // when
    module.onRedirect(param);
    // then
    assertReportedEvidence(expected);
  }

  @TableTest({
    "scenario | value                     | reported",
    "null uri |                           | false   ",
    "tainted  | http://dummy.location.com | true    "
  })
  void iastModuleDetectsUriRedirect(URI value, boolean reported) {
    // setup
    ctx.getTaintedObjects().taint(value, Ranges.forObject(new Source(SourceTypes.NONE, null, null)));
    // when
    module.onURIRedirect(value);
    // then
    if (reported) {
      ArgumentCaptor<Vulnerability> captor = ArgumentCaptor.forClass(Vulnerability.class);
      verify(reporter).report(any(), captor.capture());
      assertVulnerability(captor.getValue());
    } else {
      verify(reporter, never()).report(any(), any());
    }
  }

  @TableTest({
    "scenario    | value      | expected  ",
    "null value  |            |           ",
    "not tainted | /var       |           ",
    "tainted     | /==>var<== | /==>var<=="
  })
  void iastModuleDetectsStringRedirectWithClassAndMethod(String value, String expected) {
    // setup
    String param = mapTainted(value);
    String clazz = "class";
    String method = "method";
    // when
    module.onRedirect(param, clazz, method);
    // then
    assertReportedEvidence(expected);
  }

  @TableTest({
    "scenario          | headerName | expected",
    "other header      | blah       | 0       ",
    "Location header   | Location   | 1       ",
    "lower case header | location   | 1       "
  })
  void ifOnHeaderReceivesALocationHeaderCallOnRedirect(String headerName, int expected) {
    // setup
    UnvalidatedRedirectModuleImpl urm = spy(new UnvalidatedRedirectModuleImpl(dependencies));
    // when
    urm.onHeader(headerName, "value");
    // then
    verify(urm, times(expected)).onRedirect("value");
  }

  @Test
  void ifAllRangesFromTaintedElementHaveRefererHeaderAsSourceIsNotAnUnvalidatedRedirect() {
    // setup
    String value = "test01";
    Source refererSource = new Source(REQUEST_HEADER_VALUE, "referer", "value");
    Range[] ranges =
        {new Range(0, 2, refererSource, NOT_MARKED), new Range(4, 1, refererSource, NOT_MARKED)};
    ctx.getTaintedObjects().taint(value, ranges);
    // when
    module.onRedirect(value);
    // then
    verify(reporter, never()).report(any(), any());
  }

  @TableTest({
      "scenario                          | value  | firstStart | firstLength | "
      + "firstOrigin          | firstName | firstValue | secondStart | secondLength | "
      + "secondOrigin           | secondName | secondValue",
      "other header name                 | test01 | 0          | 2           | REQUEST_"
      + "HEADER_VALUE | referer   | value      | 4           | 1            | REQUEST_"
      + "HEADER_VALUE   | other      | value      ",
      "parameter named referer           | test02 | 0          | 2           | REQUEST_"
      + "HEADER_VALUE | referer   | value      | 4           | 1            | REQUEST_"
      + "PARAMETER_NAME | referer    | value      ",
      "unnamed header, parameter referer | test03 | 0          | 2           | REQUEST_"
      + "HEADER_VALUE |           |            | 4           | 1            | REQUEST_"
      + "PARAMETER_NAME | referer    | value      "
  })
  void ifNotAllRangesFromTaintedElementHaveRefererHeaderAsSourceIsAnUnvalidatedRedirect(
      String value,
      int firstStart,
      int firstLength,
      byte firstOrigin,
      String firstName,
      String firstValue,
      int secondStart,
      int secondLength,
      byte secondOrigin,
      String secondName,
      String secondValue
  ) {
    // setup
    Range[] ranges = {
        new Range(
            firstStart,
            firstLength,
            new Source(firstOrigin, firstName, firstValue),
            NOT_MARKED
    ),
        new Range(
            secondStart,
            secondLength,
            new Source(secondOrigin, secondName, secondValue),
            NOT_MARKED
    )
    };
    ctx.getTaintedObjects().taint(value, ranges);
    // when
    module.onRedirect(value);
    // then
    verify(reporter).report(any(), any());
  }

  /**
   * Converts a {@link SourceTypes} constant name to its value.
   */
  @TypeConverter
  public static byte toSourceType(String name) {
    switch (name) {
      case "REQUEST_HEADER_VALUE":
        return REQUEST_HEADER_VALUE;
      case "REQUEST_PARAMETER_NAME":
        return REQUEST_PARAMETER_NAME;
      default:
        throw new IllegalArgumentException("Unknown source type: " + name);
    }
  }

  @Test
  void ifAllRangesFromTaintedElementHaveUnvalidatedRedirectMarkVulnerabilityIsNotReported() {
    // given
    String value = "test";
    Range[] ranges = {
        new Range(
            0,
            2,
            new Source(REQUEST_HEADER_VALUE, "referer", "value"),
            UNVALIDATED_REDIRECT_MARK
    ),
        new Range(
            4,
            1,
            new Source(REQUEST_PARAMETER_NAME, "referer", "value"),
            UNVALIDATED_REDIRECT_MARK
    )
    };
    ctx.getTaintedObjects().taint(value, ranges);
    // when
    module.onRedirect(value);
    // then
    verify(reporter, never()).report(any(), any());
  }

  private void assertReportedEvidence(String expected) {
    if (expected != null) {
      ArgumentCaptor<Vulnerability> captor = ArgumentCaptor.forClass(Vulnerability.class);
      verify(reporter).report(any(), captor.capture());
      assertEvidence(captor.getValue(), expected);
    } else {
      verify(reporter, never()).report(any(), any());
    }
  }

  private String mapTainted(String value) {
    String result = addFromTaintFormat(ctx.getTaintedObjects(), value, NOT_MARKED);
    objectHolder.add(result);
    return result;
  }

  private static void assertVulnerability(Vulnerability vuln) {
    assertNotNull(vuln);
    assertEquals(VulnerabilityType.UNVALIDATED_REDIRECT, vuln.getType());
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
