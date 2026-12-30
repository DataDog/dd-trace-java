package com.datadog.iast.sink;

import static datadog.trace.api.iast.InstrumentationBridgeTestHelper.clearIastModules;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.datadog.iast.IastModuleImplJavaTestBase;
import com.datadog.iast.model.Source;
import com.datadog.iast.model.Vulnerability;
import com.datadog.iast.model.VulnerabilityType;
import com.datadog.iast.taint.Ranges;
import datadog.context.Context;
import datadog.trace.api.iast.SourceTypes;
import datadog.trace.test.junit.utils.context.AllowContextTestingExtension;
import datadog.trace.test.junit.utils.context.LegacyContextTestingExtension;
import foo.bar.VisitableClass;
import java.util.AbstractList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;

@ExtendWith({AllowContextTestingExtension.class, LegacyContextTestingExtension.class})
class TrustBoundaryViolationModuleTest extends IastModuleImplJavaTestBase {

  private TrustBoundaryViolationModuleImpl module;

  @BeforeEach
  void setup() {
    clearIastModules();
    module = new TrustBoundaryViolationModuleImpl(dependencies);
  }

  @Test
  void reportTrustBoundaryVulnerabilityWithoutContext() {
    when(tracer.currentContext()).thenReturn(Context.root());

    // when
    module.onSessionValue("test", "a value");

    // then
    verifyNoInteractions(reporter);
  }

  @Test
  void reportTrustBoundaryVulnerabilityForNullValue() {
    // when
    module.onSessionValue("test", null);

    // then
    verifyNoInteractions(reporter);
  }

  @Test
  void reportTrustBoundaryVulnerabilityForTaintedName() {
    // given
    String name = "name";
    taint(name);

    // when
    module.onSessionValue(name, "value");

    // then
    assertVulnerability(name);
  }

  @Test
  void reportTrustBoundaryVulnerabilityForTaintedValue() {
    // given
    String name = "name";
    String badValue = "theValue";
    taint(badValue);

    // when
    module.onSessionValue(name, badValue);

    // then
    assertVulnerability(badValue);
  }

  @Test
  void reportTrustBoundaryVulnerabilityForTaintedValueWithinCollection() {
    // given
    String name = "name";
    String badValue = "badValue";
    taint(badValue);
    List<String> values = Arrays.asList("A", "B", badValue);

    // when
    module.onSessionValue(name, values);

    // then
    assertVulnerability(badValue);
  }

  @Test
  void reportTrustBoundaryVulnerabilityForTaintedValueWithinArray() {
    // given
    String name = "name";
    String badValue = "badValue";
    taint(badValue);
    String[] values = {"A", "B", badValue};

    // when
    module.onSessionValue(name, values);

    // then
    assertVulnerability(badValue);
  }

  @Test
  void reportTrustBoundaryVulnerabilityForTaintedValueWithinMap() {
    // given
    String name = "name";
    String badValue = "badValue";
    taint(badValue);
    Map<String, String> values = new HashMap<>();
    values.put("A", "A");
    values.put("B", "B");
    values.put("C", badValue);

    // when
    module.onSessionValue(name, values);

    // then
    assertVulnerability(badValue);
  }

  @Test
  void testThatReporterShouldNotReportTbvWithUnknownClasses() {
    // given
    String name = "name";
    String badValue = "badValue";
    taint(badValue);
    VisitableClass visitable = new VisitableClass();
    visitable.setName(badValue);

    // when
    module.onSessionValue(name, visitable);

    // then
    verify(reporter, never()).report(any(), any(Vulnerability.class));

    // when
    module.onSessionValue(name, new UntouchableList<>(badValue));

    // then
    verify(reporter, never()).report(any(), any(Vulnerability.class));
  }

  private void taint(String value) {
    ctx.getTaintedObjects()
        .taint(value, Ranges.forCharSequence(value, new Source(SourceTypes.NONE, null, null)));
  }

  private void assertVulnerability(String expectedValue) {
    ArgumentCaptor<Vulnerability> captor = ArgumentCaptor.forClass(Vulnerability.class);
    verify(reporter).report(any(), captor.capture());
    Vulnerability vuln = captor.getValue();
    assertNotNull(vuln);
    assertEquals(VulnerabilityType.TRUST_BOUNDARY_VIOLATION, vuln.getType());
    assertNotNull(vuln.getLocation());
    assertEquals(expectedValue, vuln.getEvidence().getValue());
  }

  /**
   * List outside of the allowed collection packages that fails on any access, ensuring the module
   * never visits it.
   */
  private static class UntouchableList<E> extends AbstractList<E> {

    private final List<E> delegate;

    @SafeVarargs
    UntouchableList(E... items) {
      delegate = Arrays.asList(items);
    }

    @Override
    public E get(int index) {
      throw new UnsupportedOperationException("Do not touch me!");
    }

    @Override
    public int size() {
      throw new UnsupportedOperationException("Do not touch me!");
    }
  }
}
