package com.datadog.iast.taint;

import static com.datadog.iast.taint.Ranges.mergeRanges;
import static datadog.trace.api.iast.SourceTypes.GRPC_BODY;
import static datadog.trace.api.iast.SourceTypes.REQUEST_HEADER_NAME;
import static datadog.trace.api.iast.SourceTypes.REQUEST_HEADER_VALUE;
import static datadog.trace.api.iast.SourceTypes.SQL_TABLE;
import static datadog.trace.api.iast.VulnerabilityMarks.NOT_MARKED;
import static datadog.trace.api.iast.VulnerabilityMarks.SQL_INJECTION_MARK;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import com.datadog.iast.model.ModelTestHelper;
import com.datadog.iast.model.Range;
import com.datadog.iast.model.Source;
import com.datadog.iast.util.HttpHeader;
import datadog.trace.api.Config;
import datadog.trace.api.iast.SourceTypes;
import datadog.trace.test.util.DDJavaSpecification;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class RangesTest extends DDJavaSpecification {
  private static final int NEGATIVE_MARK = 1 << 31;
  private static final int MAX_RANGE_COUNT = Config.get().getIastMaxRangeCount();
  /**
   * Token of the list cells standing for a {@code null} element.
   */
  private static final String NULL_ELEMENT = "null";

  @TableTest({
    "scenario  | value",
    "empty     | ''   ",
    "one char  | x    ",
    "two chars | xx   "
  })
  void forString(String value) {
    // given
    Source source = new Source(SourceTypes.NONE, null, null);
    // when
    Range[] result = Ranges.forCharSequence(value, source, SQL_INJECTION_MARK);
    // then
    assertNotNull(result);
    assertEquals(1, result.length);
    assertEquals(0, result[0].getStart());
    assertEquals(value.length(), result[0].getLength());
    assertEquals(source, result[0].getSource());
    assertEquals(SQL_INJECTION_MARK, result[0].getMarks());
  }

  /**
   * The {@code srcStarts} and {@code expectedStarts} columns list the starts of ranges of length 1,
   * a {@value #NULL_ELEMENT} item being a {@code null} range.
   */
  @TableTest({
    "scenario                     | dstPos | dstLen | shift | srcStarts | expectedStarts",
    "nothing into empty           | 0      | 0      | 0     | []        | []            ",
    "nothing into empty, shift 1  | 0      | 0      | 1     | []        | []            ",
    "nothing into empty, shift -1 | 0      | 0      | -1    | []        | []            ",
    "nothing to copy              | 0      | 1      | 0     | []        | [null]        ",
    "nothing to copy, shift 1     | 0      | 1      | 1     | []        | [null]        ",
    "nothing to copy, shift -1    | 0      | 1      | -1    | []        | [null]        ",
    "copy                         | 0      | 1      | 0     | [1]       | [1]           ",
    "copy, shift 1                | 0      | 1      | 1     | [1]       | [2]           ",
    "copy, shift -1               | 0      | 1      | -1    | [1]       | [0]           ",
    "copy into larger             | 0      | 2      | 0     | [1]       | [1, null]     ",
    "copy into larger, shift 1    | 0      | 2      | 1     | [1]       | [2, null]     ",
    "copy into larger, shift -1   | 0      | 2      | -1    | [1]       | [0, null]     ",
    "copy at position 1           | 1      | 2      | 0     | [1]       | [null, 1]     ",
    "copy at position 1, shift 1  | 1      | 2      | 1     | [1]       | [null, 2]     ",
    "copy at position 1, shift -1 | 1      | 2      | -1    | [1]       | [null, 0]     "
  })
  void copyShift(
      int dstPos,
      int dstLen,
      int shift,
      List<String> srcStarts,
      List<String> expectedStarts
  ) {
    // given
    Range[] src = rangesFromStarts(srcStarts);
    Range[] dst = new Range[dstLen];
    Range[] expected = rangesFromStarts(expectedStarts);
    // when
    Ranges.copyShift(src, dst, dstPos, shift);
    // then
    assertArrayEquals(expected, dst);
  }

  @Test
  void forObject() {
    // given
    Source source = new Source(SourceTypes.NONE, null, null);
    // when
    Range[] result = Ranges.forObject(source, SQL_INJECTION_MARK);
    // then
    assertNotNull(result);
    assertEquals(1, result.length);
    assertEquals(0, result[0].getStart());
    assertEquals(Integer.MAX_VALUE, result[0].getLength());
    assertEquals(source, result[0].getSource());
    assertEquals(SQL_INJECTION_MARK, result[0].getMarks());
  }

  @Test
  void highestPriorityRange() {
    // given
    Range range1 = new Range(0, 1, null, NOT_MARKED);
    Range range2 = new Range(0, 1, null, SQL_INJECTION_MARK);
    Range range3 = new Range(0, 1, null, NOT_MARKED);
    Range range4 = new Range(0, 1, null, NEGATIVE_MARK);
    Range[] allNotMarked = {range1, range3};
    Range[] notAllMarked = {range1, range2, range3, range4};
    Range[] allMarked = {range2, range4};
    // when
    Range result = Ranges.highestPriorityRange(allNotMarked);
    // then
    assertEquals(range1, result);
    // when
    result = Ranges.highestPriorityRange(notAllMarked);
    // then
    assertEquals(range2, result);
    // when
    result = Ranges.highestPriorityRange(allMarked);
    // then
    assertEquals(range2, result);
  }

  @Test
  void copyWithPosition() {
    // given
    Source source = new Source(SourceTypes.NONE, null, null);
    Range range = new Range(0, 1, source, SQL_INJECTION_MARK);
    // when
    Range result = Ranges.copyWithPosition(range, 2, 4);
    // then
    assertNotNull(result);
    assertEquals(2, result.getStart());
    assertEquals(4, result.getLength());
    assertEquals(source, result.getSource());
    assertEquals(SQL_INJECTION_MARK, result.getMarks());
  }

  /**
   * The {@code markName} column is a vulnerability type name, or {@code NEGATIVE_MARK}.
   */
  @TableTest({
    "scenario             | markName            ",
    "xpath injection      | XPATH_INJECTION     ",
    "unvalidated redirect | UNVALIDATED_REDIRECT",
    "ldap injection       | LDAP_INJECTION      ",
    "command injection    | COMMAND_INJECTION   ",
    "path traversal       | PATH_TRAVERSAL      ",
    "sql injection        | SQL_INJECTION       ",
    "ssrf                 | SSRF                ",
    "negative mark        | NEGATIVE_MARK       "
  })
  void getNotMarkedRanges(String markName) throws ReflectiveOperationException {
    // given
    int mark = mark(markName);
    Range range1 = new Range(0, 1, null, NOT_MARKED);
    Range range2 = new Range(0, 1, null, mark);
    Range range3 = new Range(0, 1, null, NOT_MARKED);
    Range range4 = new Range(0, 1, null, mark);
    Range[] allNotMarked = {range1, range3};
    Range[] notAllMarked = {range1, range2, range3, range4};
    Range[] allMarked = {range2, range4};
    Range[] empty = new Range[0];
    // when
    Range[] result = Ranges.getNotMarkedRanges(null, NOT_MARKED);
    // then
    assertNull(result);
    // when
    result = Ranges.getNotMarkedRanges(empty, NOT_MARKED);
    // then
    assertArrayEquals(empty, result);
    // when
    result = Ranges.getNotMarkedRanges(allMarked, mark);
    // then
    assertNull(result);
    // when
    result = Ranges.getNotMarkedRanges(allNotMarked, NOT_MARKED);
    // then
    assertArrayEquals(allNotMarked, result);
    // when
    result = Ranges.getNotMarkedRanges(notAllMarked, mark);
    // then
    assertEquals(2, result.length);
    assertSame(range1, result[0]);
    assertSame(range3, result[1]);
  }

  /**
   * The count columns are numbers, or {@code MAX_RANGE_COUNT} for the configured limit.
   */
  @TableTest({
    "scenario          | offset | left            | right           | expected       ",
    "one each          | 0      | 1               | 1               | 2              ",
    "max left          | 0      | MAX_RANGE_COUNT | 1               | MAX_RANGE_COUNT",
    "max right         | 0      | 1               | MAX_RANGE_COUNT | MAX_RANGE_COUNT",
    "max both          | 0      | MAX_RANGE_COUNT | MAX_RANGE_COUNT | MAX_RANGE_COUNT",
    "one each, offset  | 10     | 1               | 1               | 2              ",
    "max left, offset  | 10     | MAX_RANGE_COUNT | 1               | MAX_RANGE_COUNT",
    "max right, offset | 10     | 1               | MAX_RANGE_COUNT | MAX_RANGE_COUNT",
    "max both, offset  | 10     | MAX_RANGE_COUNT | MAX_RANGE_COUNT | MAX_RANGE_COUNT"
  })
  void mergeRangesWithLimits(int offset, String left, String right, String expected) {
    // given
    Range[] leftRanges = rangesFor(rangeCount(left));
    Range[] rightRanges = rangesFor(rangeCount(right));
    // when
    Range[] merged = mergeRanges(offset, leftRanges, rightRanges);
    // then
    assertEquals(rangeCount(expected), merged.length);
  }

  /**
   * The {@code ranges} items are {@link HttpHeader} names for values of that header, or {@code
   * GRPC_BODY} for a body value.
   */
  @TableTest({
    "scenario                | header  | ranges               | expected",
    "no ranges               | REFERER | []                   | true    ",
    "same header             | REFERER | [REFERER]            | true    ",
    "other header            | REFERER | [LOCATION]           | false   ",
    "not a header            | REFERER | [GRPC_BODY]          | false   ",
    "same header and not one | REFERER | [REFERER, GRPC_BODY] | false   ",
    "same and other header   | REFERER | [REFERER, LOCATION]  | false   "
  })
  void allRangesComingFromHeader(HttpHeader header, List<String> ranges, boolean expected) {
    // when
    boolean allRangesFrom = Ranges.allRangesFromHeader(header, headerRanges(ranges));
    // then
    assertEquals(expected, allRangesFrom);
  }

  /**
   * The {@code ranges} items use the notation of {@link #allRangesComingFromHeader}.
   */
  @TableTest({
    "scenario           | ranges               | expected",
    "no ranges          | []                   | true    ",
    "referer            | [REFERER]            | true    ",
    "location           | [LOCATION]           | true    ",
    "not a header       | [GRPC_BODY]          | false   ",
    "header and not one | [REFERER, GRPC_BODY] | false   ",
    "two headers        | [REFERER, LOCATION]  | true    "
  })
  void allRangesComingFromAnyHeader(List<String> ranges, boolean expected) {
    // when
    boolean allRangesFrom = Ranges.allRangesFromAnyHeader(headerRanges(ranges));
    // then
    assertEquals(expected, allRangesFrom);
  }

  /**
   * Ranges are written as {@code [start, length]}.
   */
  @TableTest({
    "scenario          | target | ranges   | expected",
    "adjacent before   | [2, 4] | [[0, 2]] | []      ",
    "overlapping start | [2, 4] | [[0, 4]] | [[2, 2]]",
    "same              | [2, 4] | [[2, 4]] | [[2, 4]]",
    "inside            | [2, 4] | [[3, 1]] | [[3, 1]]",
    "overlapping end   | [2, 4] | [[4, 4]] | [[4, 2]]",
    "adjacent after    | [2, 4] | [[6, 4]] | []      "
  })
  void intersectionOfRanges(
      List<Integer> target,
      List<List<Integer>> ranges,
      List<List<Integer>> expected
  ) {
    // when
    Range[] intersection = Ranges.intersection(range(target), ranges(ranges));
    // then
    assertSameRanges(ranges(expected), intersection);
  }

  /**
   * Ranges are written as {@code [start, length]}.
   */
  @TableTest({
      "scenario                                | offset | length | ranges                "
      + "    | expected        ",
      "range inside                            | 1      | 7      | [[4, 3]]              "
      + "    | [[3, 3]]        ",
      "before range                            | 0      | 4      | [[4, 3]]              "
      + "    | []              ",
      "after range                             | 7      | 2      | [[4, 3]]              "
      + "    | []              ",
      "overlapping range start                 | 1      | 4      | [[4, 3]]              "
      + "    | [[3, 1]]        ",
      "overlapping range start, longer         | 1      | 5      | [[4, 3]]              "
      + "    | [[3, 2]]        ",
      "same as range                           | 4      | 3      | [[4, 3]]              "
      + "    | [[0, 3]]        ",
      "overlapping range end                   | 6      | 2      | [[4, 3]]              "
      + "    | [[0, 1]]        ",
      "overlapping range end, longer           | 5      | 3      | [[4, 3]]              "
      + "    | [[0, 2]]        ",
      "range prefix                            | 4      | 2      | [[4, 3]]              "
      + "    | [[0, 2]]        ",
      "two ranges inside                       | 1      | 9      | [[2, 3], [6, 3], [15, "
      + "1]] | [[1, 3], [5, 3]]",
      "before ranges                           | 1      | 1      | [[2, 3], [6, 3], [15, "
      + "1]] | []              ",
      "between ranges                          | 5      | 1      | [[2, 3], [6, 3], [15, "
      + "1]] | []              ",
      "after second range                      | 9      | 1      | [[2, 3], [6, 3], [15, "
      + "1]] | []              ",
      "overlapping first range start           | 1      | 3      | [[2, 3], [6, 3], [15, "
      + "1]] | [[1, 2]]        ",
      "first range prefix                      | 2      | 2      | [[2, 3], [6, 3], [15, "
      + "1]] | [[0, 2]]        ",
      "first range                             | 2      | 3      | [[2, 3], [6, 3], [15, "
      + "1]] | [[0, 3]]        ",
      "first range and second range start      | 1      | 7      | [[2, 3], [6, 3], [15, "
      + "1]] | [[1, 3], [5, 2]]",
      "from first range to second range middle | 2      | 6      | [[2, 3], [6, 3], [15, "
      + "1]] | [[0, 3], [4, 2]]",
      "first and second ranges                 | 2      | 7      | [[2, 3], [6, 3], [15, "
      + "1]] | [[0, 3], [4, 3]]",
      "second range start                      | 5      | 3      | [[2, 3], [6, 3], [15, "
      + "1]] | [[1, 2]]        ",
      "second range prefix                     | 6      | 2      | [[2, 3], [6, 3], [15, "
      + "1]] | [[0, 2]]        ",
      "second range                            | 6      | 3      | [[2, 3], [6, 3], [15, "
      + "1]] | [[0, 3]]        ",
      "first range end and second range        | 4      | 5      | [[2, 3], [6, 3], [15, "
      + "1]] | [[0, 1], [2, 3]]",
      "first range end and second range start  | 4      | 4      | [[2, 3], [6, 3], [15, "
      + "1]] | [[0, 1], [2, 2]]"
  })
  void forSubstring(
      int offset,
      int length,
      List<List<Integer>> ranges,
      List<List<Integer>> expected
  ) {
    // when
    Range[] result = Ranges.forSubstring(offset, length, ranges(ranges));
    // then
    assertSameRanges(ranges(expected), result);
  }

  /**
   * Ranges are written as {@code [start, length]}.
   */
  @TableTest({
      "scenario                  | left             | right            | expected        "
      + "                ",
      "both empty                | []               | []               | []              "
      + "                ",
      "empty left                | []               | [[2, 2]]         | [[2, 2]]        "
      + "                ",
      "empty right               | [[2, 2]]         | []               | [[2, 2]]        "
      + "                ",
      "same ranges               | [[2, 2]]         | [[2, 2]]         | [[2, 2], [2, 2]]"
      + "                ",
      "left before right         | [[0, 2]]         | [[2, 2]]         | [[0, 2], [2, 2]]"
      + "                ",
      "left after right          | [[4, 2]]         | [[2, 2]]         | [[2, 2], [4, 2]]"
      + "                ",
      "left containing right     | [[0, 6]]         | [[2, 2]]         | [[0, 6], [2, 2]]"
      + "                ",
      "right between left ranges | [[0, 2], [4, 2]] | [[2, 2]]         | [[0, 2], [2, 2],"
      + " [4, 2]]        ",
      "interleaved               | [[2, 2], [6, 2]] | [[0, 2], [4, 2]] | [[0, 2], [2, 2],"
      + " [4, 2], [6, 2]]"
  })
  void mergeRangesKeepingOrder(
      List<List<Integer>> left,
      List<List<Integer>> right,
      List<List<Integer>> expected
  ) {
    // when
    Range[] result = Ranges.mergeRangesSorted(ranges(left), ranges(right));
    // then
    assertArrayEquals(ranges(expected), result);
  }

  /**
   * Ranges are written as {@code [start, length]}: the first one has origin 1 and the value of the
   * {@code firstValue} column, the second one has origin 2 and value {@code 3}. {@code \\r} and
   * {@code \\n} in the strings stand for line breaks.
   */
  @TableTest({
      "scenario                      | input                  | indentation | firstValue "
      + "  | ranges             | expected         ",
      "indent                        | '123\\n123'            | 4           | 123        "
      + "  | [[0, 3], [6, 1]]   | [[4, 3], [14, 1]]",
      "indent, CRLF                  | '123\\r\\n123'         | 4           | 123        "
      + "  | [[0, 3], [7, 1]]   | [[4, 3], [14, 1]]",
      "indent, range across lines    | '123\\n123'            | 4           | '123\\n1'  "
      + "  | [[0, 5], [6, 1]]   | [[4, 9], [14, 1]]",
      "indent, range across CRLF     | '123\\r\\n123'         | 4           | "
      + "'123\\r\\n1' | [[0, 6], [7, 1]]   | [[4, 9], [14, 1]]",
      "no indent                     | '123\\n123'            | 0           | 123        "
      + "  | [[0, 3], [6, 1]]   | [[0, 3], [6, 1]] ",
      "no indent, CRLF               | '123\\r\\n123'         | 0           | 123        "
      + "  | [[0, 3], [7, 1]]   | [[0, 3], [6, 1]] ",
      "no indent, range across lines | '123\\n123'            | 0           | '123\\n1'  "
      + "  | [[0, 5], [6, 1]]   | [[0, 5], [6, 1]] ",
      "no indent, range across CRLF  | '123\\r\\n123'         | 0           | "
      + "'123\\r\\n1' | [[0, 6], [7, 1]]   | [[0, 5], [6, 1]] ",
      "outdent                       | '    123\\n    123'    | -4          | 123        "
      + "  | [[4, 3], [14, 1]]  | [[0, 3], [6, 1]] ",
      "outdent, CRLF                 | '    123\\r\\n    123' | -4          | 123        "
      + "  | [[4, 3], [15, 1]]  | [[0, 3], [6, 1]] ",
      "outdent, range across lines   | '    123\\n    123'    | -4          | '123\\n1'  "
      + "  | [[4, 9], [14, 1]]  | [[0, 5], [6, 1]] ",
      "outdent, range across CRLF    | '    123\\r\\n    123' | -4          | "
      + "'123\\r\\n1' | [[4, 10], [15, 1]] | [[0, 5], [6, 1]] "
  })
  void forIndentation(
      String input,
      int indentation,
      String firstValue,
      List<List<Integer>> ranges,
      List<List<Integer>> expected
  ) {
    // given
    String firstSourceValue = unescape(firstValue);
    // when
    Range[] result = Ranges.forIndentation(
        unescape(input),
        indentation,
        indentationRanges(ranges, firstSourceValue)
    );
    // then
    assertArrayEquals(indentationRanges(expected, firstSourceValue), result);
  }

  /**
   * Ranges are written as {@code [start, length]}.
   */
  @TableTest({
      "scenario              | start | end | newLength | range  | offset | diffLength | "
      + "expected        ",
      "no diff               | 1     | 3   | 2         | [0, 8] | 0      | 0          | "
      + "[[0, 1], [3, 5]]",
      "no diff, offset 2     | 1     | 3   | 2         | [0, 8] | 2      | 0          | "
      + "[[2, 1], [5, 5]]",
      "no diff, offset -1    | 2     | 4   | 2         | [1, 8] | -1     | 0          | "
      + "[[0, 1], [3, 5]]",
      "diff -1               | 1     | 3   | 3         | [0, 8] | 0      | -1         | "
      + "[[0, 1], [4, 3]]",
      "diff -1, offset 2     | 1     | 3   | 3         | [0, 8] | 2      | -1         | "
      + "[[2, 1], [6, 3]]",
      "diff -1, offset -1    | 2     | 3   | 2         | [1, 8] | -1     | -1         | "
      + "[[0, 1], [3, 4]]",
      "diff 1                | 1     | 3   | 3         | [0, 8] | 0      | 1          | "
      + "[[0, 1], [4, 5]]",
      "diff 1, offset 2      | 1     | 3   | 3         | [0, 8] | 2      | 1          | "
      + "[[2, 1], [6, 5]]",
      "diff 1, offset -1     | 2     | 3   | 2         | [1, 8] | -1     | 1          | "
      + "[[0, 1], [3, 6]]",
      "split after range end | 8     | 10  | 2         | [0, 8] | 0      | 0          | "
      + "[[0, 8]]        ",
      "split before range    | 1     | 3   | 2         | [8, 8] | 0      | 0          | "
      + "[]              "
  })
  void splitRanges(
      int start,
      int end,
      int newLength,
      List<Integer> range,
      int offset,
      int diffLength,
      List<List<Integer>> expected
  ) {
    // when
    Range[] result = Ranges.splitRanges(start, end, newLength, range(range), offset, diffLength);
    // then
    assertArrayEquals(ranges(expected), result);
  }

  /**
   * The {@code ranges} and {@code expected} items are {@code sqlTable} for a range from a SQL table
   * or {@code headerName} for a range from a header name. The {@code sources} items are {@link
   * SourceTypes} names.
   */
  @TableTest({
      "scenario                       | ranges                 | sources                 "
      + "             | expected              ",
      "excluded table                 | [sqlTable, headerName] | [SQL_TABLE]             "
      + "             | [headerName]          ",
      "excluded table and query       | [sqlTable, headerName] | [SQL_TABLE, REQUEST_"
      + "QUERY]           | [headerName]          ",
      "excluded header name           | [sqlTable, headerName] | [REQUEST_HEADER_NAME]   "
      + "             | [sqlTable]            ",
      "nothing excluded               | [sqlTable, headerName] | [REQUEST_QUERY]         "
      + "             | [sqlTable, headerName]",
      "excluded query and header name | [sqlTable, headerName] | [REQUEST_QUERY, REQUEST_"
      + "HEADER_NAME] | [sqlTable]            ",
      "no ranges                      | []                     | [SQL_TABLE]             "
      + "             | []                    "
  })
  void excludeRangesBySource(List<String> ranges, List<String> sources, List<String> expected)
      throws ReflectiveOperationException {
    // when
    Range[] result = Ranges.excludeRangesBySource(sourceRanges(ranges), bitSetOf(sources));
    // then
    assertArrayEquals(sourceRanges(expected), result);
  }

  private static int mark(String name) throws ReflectiveOperationException {
    return "NEGATIVE_MARK".equals(name)
        ? NEGATIVE_MARK
        : ModelTestHelper.vulnerabilityType(name).mark();
  }

  private static int rangeCount(String value) {
    return "MAX_RANGE_COUNT".equals(value) ? MAX_RANGE_COUNT : Integer.parseInt(value);
  }

  /**
   * Builds ranges of length 1 from their starts, with sources named after their order.
   */
  private static Range[] rangesFromStarts(List<String> starts) {
    Range[] ranges = new Range[starts.size()];
    int sourceIndex = 0;
    for (int index = 0; index < ranges.length; index++) {
      String start = starts.get(index);
      if (NULL_ELEMENT.equals(start)) {
        continue;
      }
      ranges[index] = new Range(
          Integer.parseInt(start),
          1,
          new Source(SourceTypes.NONE, String.valueOf(sourceIndex), null),
          NOT_MARKED
      );
      sourceIndex++;
    }
    return ranges;
  }

  private static Range[] rangesFor(int count) {
    Range[] ranges = new Range[count];
    for (int index = 0; index < count; index++) {
      ranges[index] = range(index, 1);
    }
    return ranges;
  }

  private static Range[] headerRanges(List<String> tokens) {
    Range[] ranges = new Range[tokens.size()];
    for (int index = 0; index < ranges.length; index++) {
      String token = tokens.get(index);
      ranges[index] = "GRPC_BODY".equals(token)
          ? rangeWithSource(0, 10, GRPC_BODY, "name")
          : rangeWithSource(0, 10, REQUEST_HEADER_VALUE, HttpHeader.valueOf(token).name);
    }
    return ranges;
  }

  private static Range[] sourceRanges(List<String> tokens) {
    Range[] ranges = new Range[tokens.size()];
    for (int index = 0; index < ranges.length; index++) {
      String token = tokens.get(index);
      ranges[index] = "sqlTable".equals(token)
          ? rangeWithSource(0, 5, SQL_TABLE, "name")
          : range(5, 3);
    }
    return ranges;
  }

  private static Range[] indentationRanges(List<List<Integer>> positions, String firstValue) {
    return new Range[] {
        rangeWithSource(positions.get(0), (byte) 1, firstValue),
        rangeWithSource(positions.get(1), (byte) 2, "3")
    };
  }

  private static Range[] ranges(List<List<Integer>> positions) {
    Range[] ranges = new Range[positions.size()];
    for (int index = 0; index < ranges.length; index++) {
      ranges[index] = range(positions.get(index));
    }
    return ranges;
  }

  private static Range range(List<Integer> position) {
    return range(position.get(0), position.get(1));
  }

  private static Range range(int start, int length) {
    return new Range(start, length, new Source(REQUEST_HEADER_NAME, "a", "b"), NOT_MARKED);
  }

  private static Range rangeWithSource(List<Integer> position, byte origin, String value) {
    return new Range(position.get(0), position.get(1), new Source(origin, null, value), NOT_MARKED);
  }

  private static Range rangeWithSource(int start, int length, byte origin, String name) {
    return new Range(start, length, new Source(origin, name, "value"), NOT_MARKED);
  }

  private static BitSet bitSetOf(List<String> sourceNames) throws ReflectiveOperationException {
    BitSet bitSet = new BitSet();
    for (String sourceName : sourceNames) {
      bitSet.set(SourceTypes.class.getField(sourceName).getByte(null));
    }
    return bitSet;
  }

  /**
   * Replaces the {@code \\r} and {@code \\n} escapes of a table cell with line breaks.
   */
  private static String unescape(String value) {
    return value.replace("\\r", "\r").replace("\\n", "\n");
  }

  /**
   * Checks that both arrays hold the same ranges in any order, a {@code null} one being empty.
   */
  private static void assertSameRanges(Range[] expected, Range[] actual) {
    List<Range> actualList = actual == null ? Collections.emptyList() : Arrays.asList(actual);
    assertEquals(expected.length, actualList.size());
    assertTrue(actualList.containsAll(Arrays.asList(expected)), () -> Arrays.toString(actual));
  }
}
