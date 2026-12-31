package com.datadog.iast.util;

import static datadog.trace.api.iast.VulnerabilityMarks.NOT_MARKED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import com.datadog.iast.model.Range;
import com.datadog.iast.model.Source;
import com.datadog.iast.taint.TaintedObjects;
import java.util.regex.Pattern;
import org.tabletest.junit.TableTest;
import org.tabletest.junit.TypeConverter;

public class StringUtilsTest {
  @TableTest({
    "scenario                  | value | pattern | expected",
    "both empty                | ''    | ''      | true    ",
    "empty pattern             | abc   | ''      | true    ",
    "different                 | abc   | def     | false   ",
    "pattern longer than value | abc   | 0abc    | false   ",
    "suffix                    | 0abc  | abc     | true    ",
    "mixed case                | abc   | aBc     | true    ",
    "single char suffix        | 0abc  | c       | true    ",
    "upper case char           | abc   | C       | true    "
  })
  void testEndsWithIgnoreCase(String value, String pattern, boolean expected) {
    // when
    boolean endsWith = StringUtils.endsWithIgnoreCase(value, pattern);
    // then
    assertEquals(expected, endsWith);
  }

  @TableTest({
    "scenario                    | value          | start | end | expected",
    "empty                       | ''             | 0     | 0   | ''      ",
    "blank                       | ' '            | 0     | 1   | ''      ",
    "no whitespaces              | abc            | 1     | 3   | bc      ",
    "leading whitespaces         | '  abc'        | 1     | 3   | a       ",
    "trailing whitespaces        | 'abc  '        | 1     | 3   | bc      ",
    "both whitespaces            | '  abc  '      | 1     | 3   | a       ",
    "inner whitespaces           | '  ab  c  '    | 2     | 6   | ab      ",
    "inner whitespaces from zero | '  ab  c  '    | 0     | 6   | ab      ",
    "only leading whitespaces    | '      ab'     | 0     | 3   | ''      ",
    "only trailing whitespaces   | '  ab        ' | 4     | 7   | ''      "
  })
  void testSubstringWithTrim(String value, int start, int end, String expected) {
    // when
    String trimmed = StringUtils.substringTrim(value, start, end);
    // then
    assertEquals(expected, trimmed);
  }

  @TableTest({
    "scenario                 | value     | start | end | expected",
    "three spaces             | '   abc'  | 0     | 3   | 3       ",
    "more spaces than range   | '    abc' | 0     | 3   | 3       ",
    "two spaces               | '  abc'   | 0     | 3   | 2       ",
    "two spaces with trailing | '  abc  ' | 0     | 3   | 2       "
  })
  void testLeadingWhitespacesMethod(String value, int start, int end, int expected) {
    // when
    int leadingWhitespaces = StringUtils.leadingWhitespaces(value, start, end);
    // then
    assertEquals(expected, leadingWhitespaces);
  }

  @TableTest({
      "scenario              | target             | pattern | replacement | ranges       "
      + "                                                                         | "
      + "rangesInput         | numOfReplacement  | expected           | expectedRanges     "
      + "                                                                                  "
      + "                       ",
      "single range          | masquita           | as      | os          | ['range(0, 8,"
      + " masquita)']                                                             | "
      + "['range(0, 2, os)'] | Integer.MAX_VALUE | mosquita           | ['range(0, 1, "
      + "masquita)', 'range(1, 2, os)', 'range(3, 5, masquita)']                           "
      + "                            ",
      "multiple ranges       | masquita           | as      | os          | ['range(0, 1,"
      + " m)', 'range(3, 2, qu)', 'range(7, 2, ta)']                              | "
      + "['range(0, 2, os)'] | Integer.MAX_VALUE | mosquita           | ['range(0, 1, m)', "
      + "'range(1, 2, os)', 'range(3, 2, qu)', 'range(7, 2, ta)']                          "
      + "                       ",
      "multiple replacements | my_outputmy_output | out     | in          | ['range(0, 4,"
      + " my_o)', 'range(5, 4, tput)', 'range(9, 4, my_o)', 'range(14, 4, tput)'] | "
      + "['range(0, 2, in)'] | Integer.MAX_VALUE | my_inputmy_input   | ['range(0, 3, my_o)"
      + "', 'range(3, 2, in)', 'range(5, 3, tput)', 'range(8, 3, my_o)', 'range(11, 2, in)"
      + "', 'range(13, 3, tput)']",
      "single replacement    | my_outputmy_output | out     | in          | ['range(0, 4,"
      + " my_o)', 'range(5, 4, tput)', 'range(9, 4, my_o)', 'range(14, 4, tput)'] | "
      + "['range(0, 2, in)'] | 1                 | my_inputmy_output  | ['range(0, 3, my_o)"
      + "', 'range(3, 2, in)', 'range(5, 3, tput)', 'range(8, 4, my_o)', 'range(13, 4, "
      + "tput)']                    ",
      "no replacement        | my_outputmy_output | out     | in          | ['range(0, 4,"
      + " my_o)', 'range(5, 4, tput)', 'range(9, 4, my_o)', 'range(14, 4, tput)'] | "
      + "['range(0, 2, in)'] | 0                 | my_outputmy_output | ['range(0, 4, my_o)"
      + "', 'range(5, 4, tput)', 'range(9, 4, my_o)', 'range(14, 4, tput)']                "
      + "                       "
  })
  void testReplaceAndTaintMethod(
      String target,
      String pattern,
      String replacement,
      Range[] ranges,
      Range[] rangesInput,
      int numOfReplacement,
      String expected,
      Range[] expectedRanges
  ) {
    // given
    TaintedObjects taintedObjects = mock(TaintedObjects.class);
    // when
    String taintedString = StringUtils.replaceAndTaint(
        taintedObjects,
        target,
        Pattern.compile(pattern),
        replacement,
        ranges,
        rangesInput,
        numOfReplacement
    );
    // then
    assertEquals(expected, taintedString);
    if (numOfReplacement > 0) {
      verify(taintedObjects).taint(expected, expectedRanges);
    } else {
      verify(taintedObjects, never()).taint(any(), any());
    }
  }

  /**
   * Converts {@code range(start, length, value)} cells to a {@link Range} whose source has a null
   * name and the given value.
   */
  @TypeConverter
  public static Range toRange(String cell) {
    String prefix = "range(";
    assertTrue(cell.startsWith(prefix) && cell.endsWith(")"), cell);
    String[] args = cell.substring(prefix.length(), cell.length() - 1).split(",");
    assertEquals(3, args.length, cell);
    int start = Integer.parseInt(args[0].trim());
    int length = Integer.parseInt(args[1].trim());
    return new Range(start, length, new Source((byte) 1, null, args[2].trim()), NOT_MARKED);
  }

  /**
   * Converts integer cells, including the {@code Integer.MAX_VALUE} symbol.
   */
  @TypeConverter
  public static int toInt(String cell) {
    return "Integer.MAX_VALUE".equals(cell) ? Integer.MAX_VALUE : Integer.parseInt(cell);
  }
}
