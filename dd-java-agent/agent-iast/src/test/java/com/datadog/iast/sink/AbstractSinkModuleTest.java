package com.datadog.iast.sink;

import static com.datadog.iast.model.VulnerabilityType.SSRF;
import static datadog.trace.api.iast.SourceTypes.REQUEST_PARAMETER_VALUE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import com.datadog.iast.IastModuleImplJavaTestBase;
import com.datadog.iast.model.Evidence;
import com.datadog.iast.model.Source;
import com.datadog.iast.propagation.PropagationModuleImpl;
import com.datadog.iast.taint.Ranges;
import datadog.trace.api.iast.Taintable;
import java.lang.ref.WeakReference;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class AbstractSinkModuleTest extends IastModuleImplJavaTestBase {
  private final StackTraceElement ignoredPackageClassElement =
      element("org.springframework.Ignored");
  private final StackTraceElement notIgnoredPackageClassElement =
      element("datadog.smoketest.NotIgnored");
  private final StackTraceElement notInIastExclusionTrie = element("not.in.iast.exclusion.Class");

  @Test
  void filterIgnoredPackageElementFromStack() {
    // given
    StackTraceElement expected = notInIastExclusionTrie;
    List<StackTraceElement> list =
        Arrays.asList(ignoredPackageClassElement, expected, notIgnoredPackageClassElement);
    // when
    StackTraceElement result = SinkModuleBase.findValidPackageForVulnerability(list.stream());
    // then
    assertEquals(expected, result);
  }

  @Test
  void notFilterNotIgnoredPackageElementFromStack() {
    // given
    StackTraceElement expected = notIgnoredPackageClassElement;
    List<StackTraceElement> list =
        Arrays.asList(ignoredPackageClassElement, expected, notInIastExclusionTrie);
    // when
    StackTraceElement result = SinkModuleBase.findValidPackageForVulnerability(list.stream());
    // then
    assertEquals(expected, result);
  }

  @Test
  void ifAllElementsAreFilteredReturnsTheFirstOne() {
    // given
    StackTraceElement expected = ignoredPackageClassElement;
    StackTraceElement ignoredPackageClassElement2 = element("java.Ignored");
    List<StackTraceElement> list = Arrays.asList(expected, ignoredPackageClassElement2);
    // when
    StackTraceElement result = SinkModuleBase.findValidPackageForVulnerability(list.stream());
    // then
    assertEquals(expected, result);
  }

  @TableTest({
    "scenario                 | type | url                            | matches",
    "URL                      | URL  | https://datadog.com/index.html | true   ",
    "URI                      | URI  | https://datadog.com/index.html | true   ",
    "URI with mixed case host | URI  | https://dAtAdOg.com/index.html | false  ",
    "URI with mixed case (2)  | URI  | https://dAtAdOg.com/index.html | false  "
  })
  void testReportingEvidenceOnObjects(String type, String url, boolean matches)
      throws MalformedURLException,
      URISyntaxException {
    // given
    SinkModuleBase sink = new SinkModuleBase(dependencies) {
    };
    PropagationModuleImpl propagation = new PropagationModuleImpl();
    Source source = new Source(REQUEST_PARAMETER_VALUE, "url", "datadog.com");
    String input = new String(source.getValue());
    ctx.getTaintedObjects().taint(input, Ranges.forCharSequence(input, source));
    Object toReport = toReport(type, url);
    // when
    propagation.taintObjectIfTainted(toReport, input);
    Evidence evidence = sink.checkInjection(SSRF, toReport);
    // then
    // The Spock original asserted inside an if block (never evaluated), expecting the range to be
    // narrowed to the source value. Since #6698 an unbound object range covers the whole evidence.
    assertSingleRangeEvidence(toReport.toString(), evidence);
    assertNotEquals(input, evidence.getValue());
    assertEquals(matches, evidence.getValue().contains(input));
  }

  @Test
  void testReportingWithTaintables() {
    // setup
    SinkModuleBase sink = new SinkModuleBase(dependencies) {
    };
    String value = "datadog.com";
    WeakReference<String> valueRef = new WeakReference<>(value);
    Source source = new Source(REQUEST_PARAMETER_VALUE, "url", valueRef);
    // and
    MockTaintable taintable = new MockTaintable();
    taintable.$$DD$setSource(source);
    String fallbackValue = "Tainted reference detected in " + taintable.getClass();
    // when: original source value is not tainted
    Evidence evidence = sink.checkInjection(SSRF, taintable);
    // then: a fallback evidence is provided
    assertSingleRangeEvidence(fallbackValue, evidence);
    // when: original source value is tainted
    ctx.getTaintedObjects().taint(value, Ranges.forCharSequence(value, source));
    evidence = sink.checkInjection(SSRF, taintable);
    // then: the proper value is set in the evidence
    assertSingleRangeEvidence(value, evidence);
    // when: original source cleared by the GC
    valueRef.clear();
    evidence = sink.checkInjection(SSRF, taintable);
    // then: a fallback evidence is provided
    assertSingleRangeEvidence(fallbackValue, evidence);
  }

  private static void assertSingleRangeEvidence(String expectedValue, Evidence evidence) {
    assertEquals(expectedValue, evidence.getValue());
    assertEquals(1, evidence.getRanges().length);
    assertEquals(0, evidence.getRanges()[0].getStart());
    assertEquals(expectedValue.length(), evidence.getRanges()[0].getLength());
  }

  private static Object toReport(String type, String url)
      throws MalformedURLException,
      URISyntaxException {
    switch (type) {
      case "URL":
        return new URL(url);
      case "URI":
        return new URI(url);
      default:
        throw new IllegalArgumentException("Unknown type: " + type);
    }
  }

  private static StackTraceElement element(String declaringClass) {
    return new StackTraceElement(declaringClass, "method", "fileName", 1);
  }

  private static class MockTaintable implements Taintable {
    private Source source;

    @Override
    public Source $$DD$getSource() {
      return source;
    }

    @Override
    public void $$DD$setSource(Source source) {
      this.source = source;
    }
  }
}
