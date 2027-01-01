package com.datadog.iast.taint;

import static com.datadog.iast.taint.TaintUtils.fromTaintFormat;
import static com.datadog.iast.taint.TaintUtils.taintFormat;
import static com.datadog.iast.taint.TaintUtils.toRanges;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import java.util.List;
import org.tabletest.junit.TableTest;

class TaintUtilsTest {
  @TableTest({
    "scenario     | value | ranges | result",
    "empty ranges | 123   | []     | 123   "
  })
  void taintFormatWithEmptyRanges(String value, List<List<Integer>> ranges, String result) {
    // expect
    assertEquals(result, taintFormat(value, toRanges(value, ranges)));
  }

  /**
   * {@code ranges} lists each range as {@code [start, length]}.
   */
  @TableTest({
    "scenario        | value | ranges                   | result               ",
    "null string     |       |                          |                      ",
    "empty string    | ''    |                          | ''                   ",
    "no ranges       | 123   |                          | 123                  ",
    "first char      | 123   | [[0, 1]]                 | ==>1<==23            ",
    "first two chars | 123   | [[0, 2]]                 | ==>12<==3            ",
    "whole string    | 123   | [[0, 3]]                 | ==>123<==            ",
    "middle char     | 123   | [[1, 1]]                 | 1==>2<==3            ",
    "last two chars  | 123   | [[1, 2]]                 | 1==>23<==            ",
    "every char      | 123   | [[0, 1], [1, 1], [2, 1]] | ==>1<====>2<====>3<=="
  })
  void taintFormatAndFromTaintFormat(String value, List<List<Integer>> ranges, String result) {
    // expect
    assertEquals(result, taintFormat(value, toRanges(value, ranges)));
    // and
    assertArrayEquals(toRanges(value, ranges), fromTaintFormat(result));
  }
}
