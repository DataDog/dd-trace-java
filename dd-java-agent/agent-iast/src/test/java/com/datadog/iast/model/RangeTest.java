package com.datadog.iast.model;

import static datadog.trace.api.iast.SourceTypes.NONE;
import static datadog.trace.api.iast.VulnerabilityMarks.NOT_MARKED;
import static datadog.trace.api.iast.VulnerabilityMarks.SQL_INJECTION_MARK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import datadog.trace.test.util.DDJavaSpecification;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.converter.ConvertWith;
import org.tabletest.junit.TableTest;
import org.tabletest.junit.TypeConverter;

public class RangeTest extends DDJavaSpecification {
  @TableTest({
    "scenario                 | start | length | shift | startResult | lengthResult | valid",
    "no shift from zero       | 0     | 1      | 0     | 0           | 1            | true ",
    "positive shift from zero | 0     | 1      | 1     | 1           | 1            | true ",
    "negative shift from zero | 0     | 1      | -1    | -1          | 1            | false",
    "no shift from one        | 1     | 1      | 0     | 1           | 1            | true ",
    "positive shift from one  | 1     | 1      | 1     | 2           | 1            | true ",
    "negative shift from one  | 1     | 1      | -1    | 0           | 1            | true "
  })
  void shift(int start, int length, int shift, int startResult, int lengthResult, boolean valid) {
    // given:
    Source source = new Source(NONE, null, null);
    Range orig = new Range(start, length, source, SQL_INJECTION_MARK);
    // when:
    Range result = orig.shift(shift);
    // then:
    assertNotNull(result);
    assertEquals(source, result.getSource());
    assertEquals(startResult, result.getStart());
    assertEquals(lengthResult, result.getLength());
    assertEquals(SQL_INJECTION_MARK, result.getMarks());
    assertEquals(valid, result.isValid());
  }

  @Test
  void shiftZero() {
    // given:
    Source source = new Source(NONE, null, null);
    Range orig = new Range(0, 1, source, NOT_MARKED);
    // when:
    Range result = orig.shift(0);
    // then:
    assertSame(orig, result);
  }

  @TableTest({
    "scenario           | marks                          | expected            ",
    "not marked         | NOT_MARKED                     |                     ",
    "SQL injection mark | SQL_INJECTION_MARK             | {SQL_INJECTION}     ",
    "multiple marks     | [SQL_INJECTION_MARK, XSS_MARK] | {SQL_INJECTION, XSS}"
  })
  void testGetMarkedVulnerabilities(
      @ConvertWith(MarksConverter.class) int marks,
      Set<VulnerabilityType> expected
  ) {
    // given:
    Source source = new Source(NONE, null, null);
    Range range = new Range(0, 1, source, marks);
    // when:
    Set<VulnerabilityType> vulnerabilities = range.getMarkedVulnerabilities();
    // then:
    assertEquals(expected, vulnerabilities);
  }

  /**
   * Converts a {@link VulnerabilityType} constant name to the constant.
   */
  @TypeConverter
  public static VulnerabilityType toVulnerabilityType(String name)
      throws ReflectiveOperationException {
    return ModelTestHelper.vulnerabilityType(name);
  }
}
