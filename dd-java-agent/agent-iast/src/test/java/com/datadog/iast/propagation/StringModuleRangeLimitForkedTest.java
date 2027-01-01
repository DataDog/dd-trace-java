package com.datadog.iast.propagation;

import static com.datadog.iast.taint.TaintUtils.addFromTaintFormat;
import static com.datadog.iast.taint.TaintUtils.getStringFromTaintFormat;
import static com.datadog.iast.taint.TaintUtils.taint;
import static com.datadog.iast.taint.TaintUtils.taintFormat;
import static datadog.trace.api.config.IastConfig.IAST_MAX_RANGE_COUNT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import com.datadog.iast.IastModuleImplJavaTestBase;
import com.datadog.iast.model.Range;
import com.datadog.iast.taint.TaintedObject;
import com.datadog.iast.taint.TaintedObjects;
import datadog.trace.api.iast.propagation.StringModule;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.tabletest.junit.TableTest;

@WithConfig(key = IAST_MAX_RANGE_COUNT, value = "2")
class StringModuleRangeLimitForkedTest extends IastModuleImplJavaTestBase {
  private StringModule module;

  @BeforeEach
  void setup() {
    module = new StringModuleImpl();
  }

  @TableTest({
    "scenario         | args                        | expected       ",
    "two ranges       | [==>1<==, ==>2<==]          | ==>1<====>2<== ",
    "third range lost | [==>1<==, ==>2<==, ==>3<==] | ==>1<====>2<==3"
  })
  void onStringConcatFactory(List<String> args, String expected) {
    // given
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    String[] taintedArgs = new String[args.size()];
    for (int index = 0; index < taintedArgs.length; index++) {
      taintedArgs[index] = hold(addFromTaintFormat(taintedObjects, args.get(index)));
    }
    StringBuilder recipe = new StringBuilder();
    int[] recipeOffsets = new int[taintedArgs.length];
    for (int index = 0; index < taintedArgs.length; index++) {
      recipe.append('\u0001');
      recipeOffsets[index] = index;
    }
    // and
    String result = getStringFromTaintFormat(expected);
    hold(expected);
    // when
    module.onStringConcatFactory(
        result,
        taintedArgs,
        recipe.toString(),
        new Object[0],
        recipeOffsets
    );
    // then
    assertTainted(result, expected);
  }

  @TableTest({
      "scenario                     | delimiter | elements                    | expected "
      + "            ",
      "two ranges                   | ''        | [==>1<==, ==>2<==]          | "
      + "==>1<====>2<==       ",
      "third range lost             | ''        | [==>1<==, ==>2<==, ==>3<==] | "
      + "==>1<====>2<==3      ",
      "two tainted delimiters       | '==>,<==' | [1, 2, 3]                   | '1==>,"
      + "<==2==>,<==3'  ",
      "third tainted delimiter lost | '==>,<==' | [1, 2, 3, 4]                | '1==>,"
      + "<==2==>,<==3,4'",
      "delimiter range after first  | '==>,<==' | [==>1<==, ==>2<==, ==>3<==] | "
      + "'==>1<====>,<==23'   "
  })
  void onStringJoin(String delimiter, List<String> elements, String expected) {
    // given
    String result = getStringFromTaintFormat(expected);
    hold(expected);
    // and
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    String taintedDelimiter = hold(addFromTaintFormat(taintedObjects, delimiter));
    // and
    CharSequence[] taintedElements = new CharSequence[elements.size()];
    for (int index = 0; index < taintedElements.length; index++) {
      taintedElements[index] = hold(addFromTaintFormat(taintedObjects, elements.get(index)));
    }
    // when
    module.onStringJoin(result, taintedDelimiter, taintedElements);
    // then
    assertTainted(result, expected);
  }

  @TableTest({
    "scenario                 | self      | count | expected             ",
    "two ranges               | ==>b<==   | 2     | ==>b<====>b<==       ",
    "third range lost         | ==>b<==   | 3     | ==>b<====>b<==b      ",
    "suffix, two ranges       | aa==>b<== | 2     | aa==>b<==aa==>b<==   ",
    "suffix, third lost       | aa==>b<== | 3     | aa==>b<==aa==>b<==aab",
    "prefix, two ranges       | ==>b<==cc | 2     | ==>b<==cc==>b<==ccbcc",
    "middle, two ranges       | a==>b<==c | 2     | a==>b<==ca==>b<==c   ",
    "middle, third range lost | a==>b<==c | 3     | a==>b<==ca==>b<==cabc"
  })
  void onStringRepeat(String self, int count, String expected) {
    // given
    String taintedSelf = hold(addFromTaintFormat(ctx.getTaintedObjects(), self));
    // and
    String result = getStringFromTaintFormat(expected);
    hold(expected);
    // when
    module.onStringRepeat(taintedSelf, count, result);
    // then
    assertTainted(result, expected);
  }

  @TableTest({
      "scenario                  | formatTainted      | argsTainted                 | "
      + "expectedTainted",
      "two ranges                | %s%s               | [==>1<==, ==>2<==]          | "
      + "==>1<====>2<== ",
      "third range lost          | %s%s%s             | [==>1<==, ==>2<==, ==>3<==] | "
      + "==>1<====>2<==3",
      "tainted format first      | ==>%s<====>%s<==%s | [1, 2, ==>3<==]             | "
      + "==>1<====>2<==3",
      "tainted format last       | %s==>%s<====>%s<== | [1, 2, ==>3<==]             | "
      + "1==>2<====>3<==",
      "tainted format range lost | %s%s==>%s<==       | [==>1<==, ==>2<==, 3]       | "
      + "==>1<====>2<==3"
  })
  void onStringFormat(String formatTainted, List<String> argsTainted, String expectedTainted) {
    // given
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    String format = addFromTaintFormat(taintedObjects, formatTainted);
    Object[] args = taintAll(argsTainted);
    String formatted = String.format(format, args);
    String expected = getStringFromTaintFormat(expectedTainted);
    // validate expectation is OK
    assertEquals(expected, formatted);
    // when
    module.onStringFormat(format, args, formatted);
    // then
    assertTaintFormat(formatted, expectedTainted);
  }

  @TableTest({
    "scenario         | literals         | argsTainted                 | expectedTainted",
    "two ranges       | ['', '', '']     | [==>1<==, ==>2<==]          | ==>1<====>2<== ",
    "third range lost | ['', '', '', ''] | [==>1<==, ==>2<==, ==>3<==] | ==>1<====>2<==3"
  })
  void onStringFormatLiterals(
      List<String> literals,
      List<String> argsTainted,
      String expectedTainted
  ) {
    // given
    Object[] args = taintAll(argsTainted);
    String expected = getStringFromTaintFormat(expectedTainted);
    // when
    module.onStringFormat(literals, args, expected);
    // then
    assertTaintFormat(expected, expectedTainted);
  }

  /**
   * Keeps {@code value} strongly reachable for the duration of the test.
   */
  private <T> T hold(T value) {
    objectHolder.add(value);
    return value;
  }

  private Object[] taintAll(List<String> valuesTainted) {
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    Object[] values = new Object[valuesTainted.size()];
    for (int index = 0; index < values.length; index++) {
      values[index] = hold(taint(taintedObjects, valuesTainted.get(index)));
    }
    return values;
  }

  private void assertTainted(String result, String expected) {
    TaintedObject tainted = ctx.getTaintedObjects().get(result);
    assertNotNull(tainted);
    assertEquals(result, tainted.get());
    assertEquals(expected, taintFormat(tainted.get().toString(), tainted.getRanges()));
  }

  private void assertTaintFormat(String value, String expectedTainted) {
    TaintedObject tainted = ctx.getTaintedObjects().get(value);
    Range[] ranges = tainted == null ? null : tainted.getRanges();
    assertEquals(expectedTainted, taintFormat(value, ranges), () -> Arrays.toString(ranges));
  }
}
