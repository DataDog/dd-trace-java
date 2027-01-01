package com.datadog.iast.propagation;

import static com.datadog.iast.propagation.StringModuleTest.CharSequenceType.STRING;
import static com.datadog.iast.taint.TaintUtils.addFromTaintFormat;
import static com.datadog.iast.taint.TaintUtils.fromTaintFormat;
import static com.datadog.iast.taint.TaintUtils.getStringFromTaintFormat;
import static com.datadog.iast.taint.TaintUtils.taint;
import static com.datadog.iast.taint.TaintUtils.taintFormat;
import static com.datadog.iast.taint.TaintUtils.taintObject;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import com.datadog.iast.IastModuleImplJavaTestBase;
import com.datadog.iast.model.Range;
import com.datadog.iast.model.Source;
import com.datadog.iast.taint.TaintedObject;
import com.datadog.iast.taint.TaintedObjects;
import datadog.trace.api.gateway.RequestContextSlot;
import datadog.trace.api.iast.SourceTypes;
import datadog.trace.api.iast.Taintable;
import datadog.trace.api.iast.propagation.StringModule;
import datadog.trace.test.junit.utils.tabletest.TableTestTypeConverters;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledForJreRange;
import org.junit.jupiter.api.condition.JRE;
import org.tabletest.junit.TableTest;
import org.tabletest.junit.TypeConverterSources;

@TypeConverterSources(TableTestTypeConverters.class)
class StringModuleTest extends IastModuleImplJavaTestBase {
  /**
   * Token of the list cells standing for a {@code null} element.
   */
  private static final String NULL_ELEMENT = "null";
  private StringModule module;

  @BeforeEach
  void setup() {
    module = new StringModuleImpl();
  }

  @TableTest({
    "scenario    | param",
    "null param  |      ",
    "empty param | ''   "
  })
  void onStringBuilderAppendNullOrEmpty(String param) {
    // given
    StringBuilder result = new StringBuilder().append(param);
    // when
    module.onStringBuilderAppend(result, param);
    // then
    verifyNoMoreMockInteractions();
  }

  @TableTest({
    "scenario     | builder | param | mockCalls",
    "null param   | 1       |       | 0        ",
    "string param | 3       | 4     | 1        "
  })
  void onStringBuilderAppendWithoutSpan(String builder, String param, int mockCalls) {
    // given
    doReturn(null).when(tracer).activeSpan();
    StringBuilder result = new StringBuilder(builder).append(param);
    // when
    module.onStringBuilderAppend(result, param);
    // then
    verifyActiveSpanCalls(mockCalls);
  }

  @TableTest({
      "scenario                    | builder               | param                 | "
      + "mockCalls | expected                                  ",
      "untainted, null param       | 123                   |                       | 0   "
      + "      | 123null                                   ",
      "untainted                   | 123                   | 456                   | 1   "
      + "      | 123456                                    ",
      "tainted builder, null param | ==>123<==             |                       | 0   "
      + "      | ==>123<==null                             ",
      "tainted builder             | ==>123<==             | 456                   | 1   "
      + "      | ==>123<==456                              ",
      "tainted param               | 123                   | ==>456<==             | 1   "
      + "      | 123==>456<==                              ",
      "both tainted                | ==>123<==             | ==>456<==             | 1   "
      + "      | ==>123<====>456<==                        ",
      "multiple ranges             | 1==>234<==5==>678<==9 | a==>bcd<==e           | 1   "
      + "      | 1==>234<==5==>678<==9a==>bcd<==e          ",
      "multiple ranges in both     | 1==>234<==5==>678<==9 | a==>bcd<==e==>fgh<==i | 1   "
      + "      | 1==>234<==5==>678<==9a==>bcd<==e==>fgh<==i"
  })
  void onStringBuilderAppend(String builder, String param, int mockCalls, String expected) {
    // given
    StringBuilder taintedBuilder = taintedBuilder(builder);
    String taintedParam = hold(addFromTaintFormat(ctx.getTaintedObjects(), param));
    // and
    hold(getStringFromTaintFormat(expected));
    // when
    taintedBuilder.append(taintedParam);
    module.onStringBuilderAppend(taintedBuilder, taintedParam);
    // then
    verifyContextLookups(mockCalls);
    assertTainted(taintedBuilder, expected);
  }

  @TableTest({
    "scenario    | param | start | end",
    "null param  |       | 0     | 0  ",
    "empty param | ''    | 0     | 0  "
  })
  void onStringBuilderAppendRangeNullOrEmpty(String param, int start, int end) {
    // given
    StringBuilder result = new StringBuilder().append((CharSequence) param, start, end);
    // when
    module.onStringBuilderAppend(result, param, start, end);
    // then
    verifyNoMoreMockInteractions();
  }

  @TableTest({
    "scenario     | builder | param | start | end | mockCalls",
    "null param   | 1       |       | 0     | 0   | 0        ",
    "string param | 3       | 4     | 0     | 0   | 1        "
  })
  void onStringBuilderAppendRangeWithoutSpan(
      String builder,
      String param,
      int start,
      int end,
      int mockCalls
  ) {
    // given
    doReturn(null).when(tracer).activeSpan();
    StringBuilder result = new StringBuilder(builder).append((CharSequence) param, start, end);
    // when
    module.onStringBuilderAppend(result, param);
    // then
    verifyActiveSpanCalls(mockCalls);
  }

  @TableTest({
      "scenario                          | builder               | param                 "
      + "| start | end | expected                                  ",
      "untainted                         | 123                   | 456                   "
      + "| 0     | 3   | 123456                                    ",
      "tainted builder                   | ==>123<==             | 456                   "
      + "| 0     | 3   | ==>123<==456                              ",
      "tainted builder, partial param    | ==>123<==             | 456                   "
      + "| 1     | 3   | ==>123<==56                               ",
      "tainted param                     | 123                   | ==>456<==             "
      + "| 0     | 3   | 123==>456<==                              ",
      "partial tainted param             | 123                   | ==>456<==             "
      + "| 1     | 2   | 123==>5<==                                ",
      "both tainted                      | ==>123<==             | ==>456<==             "
      + "| 0     | 3   | ==>123<====>456<==                        ",
      "multiple ranges                   | 1==>234<==5==>678<==9 | a==>bcd<==e           "
      + "| 0     | 5   | 1==>234<==5==>678<==9a==>bcd<==e          ",
      "multiple ranges in both           | 1==>234<==5==>678<==9 | a==>bcd<==e==>fgh<==i "
      + "| 0     | 9   | 1==>234<==5==>678<==9a==>bcd<==e==>fgh<==i",
      "multiple ranges, param suffix     | 1==>234<==5==>678<==9 | a==>bcd<==e==>fgh<==i "
      + "| 5     | 9   | 1==>234<==5==>678<==9==>fgh<==i           ",
      "multiple ranges, param range only | 1==>234<==5==>678<==9 | a==>bcd<==e==>fgh<==i "
      + "| 5     | 8   | 1==>234<==5==>678<==9==>fgh<==            "
  })
  void onStringBuilderAppendRange(String builder, String param, int start, int end, String expected) {
    // given
    StringBuilder taintedBuilder = taintedBuilder(builder);
    String taintedParam = hold(addFromTaintFormat(ctx.getTaintedObjects(), param));
    taintedBuilder.append(taintedParam, start, end);
    // and
    hold(getStringFromTaintFormat(expected));
    // when
    module.onStringBuilderAppend(taintedBuilder, taintedParam, start, end);
    // then
    assertTainted(taintedBuilder, expected);
  }

  @TableTest({
    "scenario    | param",
    "null param  |      ",
    "empty param | ''   "
  })
  void onStringBuilderInitNullOrEmpty(String param) {
    // given
    StringBuilder result = new StringBuilder().append(param);
    // when
    module.onStringBuilderInit(result, param);
    // then
    verifyNoMoreMockInteractions();
  }

  @TableTest({
    "scenario     | param | mockCalls",
    "null param   |       | 0        ",
    "string param | 4     | 1        "
  })
  void onStringBuilderInitWithoutSpan(String param, int mockCalls) {
    // given
    doReturn(null).when(tracer).activeSpan();
    StringBuilder result = new StringBuilder().append(param);
    // when
    module.onStringBuilderInit(result, param);
    // then
    verifyActiveSpanCalls(mockCalls);
  }

  @TableTest({
    "scenario        | param                 | mockCalls | expected             ",
    "null param      |                       | 0         | 'null'               ",
    "untainted       | 123                   | 1         | 123                  ",
    "tainted         | ==>123<==             | 1         | ==>123<==            ",
    "multiple ranges | a==>bcd<==e==>fgh<==i | 1         | a==>bcd<==e==>fgh<==i"
  })
  void onStringBuilderInit(String param, int mockCalls, String expected) {
    // given
    StringBuilder builder = taintedBuilder("");
    String taintedParam = hold(addFromTaintFormat(ctx.getTaintedObjects(), param));
    // and
    hold(getStringFromTaintFormat(expected));
    // when
    builder.append(taintedParam);
    module.onStringBuilderInit(builder, taintedParam);
    // then
    verifyContextLookups(mockCalls);
    assertTainted(builder, expected);
  }

  @Test
  void onStringBuilderToStringWithoutSpan() {
    // given
    doReturn(null).when(tracer).activeSpan();
    StringBuilder builder = new StringBuilder("1");
    String result = builder.toString();
    // when
    module.onStringBuilderToString(builder, result);
    // then
    verifyActiveSpanCalls(1);
  }

  @TableTest({
    "scenario          | builder      | expected    ",
    "untainted         | 123          | 123         ",
    "tainted           | ==>123<==    | ==>123<==   ",
    "partially tainted | ==>123<==456 | ==>123<==456"
  })
  void onStringBuilderToString(String builder, String expected) {
    // given
    StringBuilder taintedBuilder = taintedBuilder(builder);
    // and
    hold(getStringFromTaintFormat(expected));
    // when
    String toString = taintedBuilder.toString();
    module.onStringBuilderToString(taintedBuilder, toString);
    // then
    verifyContextLookups(1);
    assertTainted(taintedBuilder, expected);
  }

  /**
   * A {@value #NULL_ELEMENT} item of the {@code args} column is a {@code null} argument.
   */
  @TableTest({
    "scenario       | args         | recipe          | recipeOffsets",
    "no args        |              | '\u0001'        | [0]          ",
    "empty          | ['']         | '\u0001'        | [0]          ",
    "empty and null | ['', null]   | '\u0001 \u0001' | [0, -1, 1]   ",
    "null and empty | [null, '']   | '\u0001 \u0001' | [0, -1, 1]   ",
    "two nulls      | [null, null] | '\u0001 \u0001' | [0, -1, 1]   ",
    "two empty      | ['', '']     | '\u0001 \u0001' | [0, -1, 1]   "
  })
  void onStringConcatFactoryNullOrEmpty(List<String> args, String recipe, int[] recipeOffsets) {
    // given
    String[] argsWithNulls = withNulls(args);
    String result = concat(argsWithNulls);
    // when
    module.onStringConcatFactory(result, argsWithNulls, recipe, null, recipeOffsets);
    // then
    verifyNoMoreMockInteractions();
  }

  /**
   * A {@value #NULL_ELEMENT} item of the {@code args} column is a {@code null} argument.
   */
  @TableTest({
    "scenario    | args      | recipe          | recipeOffsets",
    "null second | [1, null] | '\u0001 \u0001' | [0, -1, 1]   ",
    "null first  | [null, 2] | '\u0001 \u0001' | [0, -1, 1]   ",
    "two strings | [3, 4]    | '\u0001 \u0001' | [0, -1, 1]   "
  })
  void onStringConcatFactoryWithoutSpan(List<String> args, String recipe, int[] recipeOffsets) {
    // given
    doReturn(null).when(tracer).activeSpan();
    String[] argsWithNulls = withNulls(args);
    String result = concat(argsWithNulls);
    // when
    module.onStringConcatFactory(result, argsWithNulls, recipe, null, recipeOffsets);
    // then
    verifyActiveSpanCalls(1);
  }

  /**
   * A {@value #NULL_ELEMENT} item of the {@code args} column is a {@code null} argument.
   */
  @TableTest({
      "scenario                              | args                                      "
      + " | recipe                                                 | constants             "
      + "    | recipeOffsets      | expected                                               "
      + "                          ",
      "untainted, null second                | [123, null]                               "
      + " | '\u0001\u0001'                                         | []                    "
      + "    | [0, 1]             | 123null                                                "
      + "                          ",
      "untainted, null first                 | [null, 123]                               "
      + " | '\u0001\u0001'                                         | []                    "
      + "    | [0, 1]             | null123                                                "
      + "                          ",
      "untainted                             | [123, 456]                                "
      + " | '\u0001\u0001'                                         | []                    "
      + "    | [0, 1]             | 123456                                                 "
      + "                          ",
      "tainted first, null second            | [==>123<==, null]                         "
      + " | '\u0001\u0001'                                         | []                    "
      + "    | [0, 1]             | ==>123<==null                                          "
      + "                          ",
      "null first, tainted second            | [null, ==>123<==]                         "
      + " | '\u0001\u0001'                                         | []                    "
      + "    | [0, 1]             | null==>123<==                                          "
      + "                          ",
      "tainted first                         | [==>123<==, 456]                          "
      + " | '\u0001\u0001'                                         | []                    "
      + "    | [0, 1]             | ==>123<==456                                           "
      + "                          ",
      "tainted second                        | [123, ==>456<==]                          "
      + " | '\u0001\u0001'                                         | []                    "
      + "    | [0, 1]             | 123==>456<==                                           "
      + "                          ",
      "both tainted                          | [==>123<==, ==>456<==]                    "
      + " | '\u0001\u0001'                                         | []                    "
      + "    | [0, 1]             | ==>123<====>456<==                                     "
      + "                          ",
      "constants, untainted, null second     | [123, null]                               "
      + " | '\u0002\u0001\u0002\u0001'                             | ['\u0001 ', ' \u0002 "
      + "']   | [-2, 0, -3, 1]     | '\u0001 123 \u0002 null'                              "
      + "                           ",
      "constants, untainted, null first      | [null, 123]                               "
      + " | '\u0002\u0001\u0002\u0001'                             | ['\u0001 ', ' \u0002 "
      + "']   | [-2, 0, -3, 1]     | '\u0001 null \u0002 123'                              "
      + "                           ",
      "constants, untainted                  | [123, 456]                                "
      + " | '\u0002\u0001\u0002\u0001'                             | ['\u0001 ', ' \u0002 "
      + "']   | [-2, 0, -3, 1]     | '\u0001 123 \u0002 456'                               "
      + "                           ",
      "constants, tainted first, null second | [==>123<==, null]                         "
      + " | '\u0002\u0001\u0002\u0001'                             | ['\u0001 ', ' \u0002 "
      + "']   | [-2, 0, -3, 1]     | '\u0001 ==>123<== \u0002 null'                        "
      + "                           ",
      "constants, null first, tainted second | [null, ==>123<==]                         "
      + " | '\u0002\u0001\u0002\u0001'                             | ['\u0001 ', ' \u0002 "
      + "']   | [-2, 0, -3, 1]     | '\u0001 null \u0002 ==>123<=='                        "
      + "                           ",
      "constants, tainted first              | [==>123<==, 456]                          "
      + " | '\u0002\u0001\u0002\u0001'                             | ['\u0001 ', ' \u0002 "
      + "']   | [-2, 0, -3, 1]     | '\u0001 ==>123<==4 \u0002 56'                         "
      + "                           ",
      "constants, tainted second             | [123, ==>456<==]                          "
      + " | '\u0002\u0001\u0002\u0001'                             | ['\u0001 ', ' \u0002 "
      + "']   | [-2, 0, -3, 1]     | '\u0001 123 \u0002 ==>456<=='                         "
      + "                           ",
      "constants, both tainted               | [==>123<==, ==>456<==]                    "
      + " | '\u0002\u0001\u0002\u0001'                             | ['\u0001 ', ' \u0002 "
      + "']   | [-2, 0, -3, 1]     | '\u0001 ==>123<== \u0002 ==>456<=='                   "
      + "                           ",
      "multiple ranges                       | [He==>llo<==, '==> W<==or==>ld<==']       "
      + " | '\u0001\u0001'                                         | []                    "
      + "    | [0, 1]             | He==>llo<====> W<==or==>ld<==                          "
      + "                          ",
      "multiple ranges, literal              | [He==>llo<==, ==>W<==or==>ld<==]          "
      + " | '\u0001 \u0001'                                        | []                    "
      + "    | [0, -1, 1]         | 'He==>llo<== ==>W<==or==>ld<=='                        "
      + "                          ",
      "tags in arguments                     | ['He==>l\u0001lo<==', '==>Wor\u0002<==ld']"
      + " | '\u0001 \u0001'                                        | []                    "
      + "    | [0, -1, 1]         | 'He==>l\u0001lo<== ==>Wor\u0002<==ld'                  "
      + "                          ",
      "three arguments, literals             | [==>one<==, ==>three<==, ==>five<==]      "
      + " | '\u0001 two \u0001 four \u0001'                        | []                    "
      + "    | [0, -5, 1, -6, 2]  | '==>one<== two ==>three<== four ==>five<=='            "
      + "                          ",
      "literals around arguments             | [==>two<==, ==>four<==]                   "
      + " | 'one \u0001 three \u0001 five'                         | []                    "
      + "    | [-4, 0, -7, 1, -5] | 'one ==>two<== three ==>four<== five'                  "
      + "                          ",
      "tags in constant                      | [==>one<==, ==>three<==, ==>five<==]      "
      + " | '\u0001 \u0002 \u0001 four \u0001'                     | ['\u0001two\u0001']   "
      + "    | [0, -7, 1, -6, 2]  | '==>one<== \u0001two\u0001 ==>three<== four "
      + "==>five<=='                          ",
      "surrogate pairs                       | [==>one<==, ==>three<==, ==>five<==]      "
      + " | '\u0001\u0002\u0001𠆢four𠆢\u0001' | ['\u0001two𠆢'] | [0, -6, 1, -8, 2]  | "
      + "'==>one<==\u0001two𠆢==>three<==𠆢four𠆢==>five<=='"
  })
  void onStringConcatFactory(
      List<String> args,
      String recipe,
      List<String> constants,
      int[] recipeOffsets,
      String expected
  ) {
    // given
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    String[] argsWithNulls = withNulls(args);
    String[] taintedArgs = new String[argsWithNulls.length];
    for (int index = 0; index < argsWithNulls.length; index++) {
      taintedArgs[index] = hold(addFromTaintFormat(taintedObjects, argsWithNulls[index]));
    }
    // and
    String result = getStringFromTaintFormat(expected);
    hold(expected);
    // when
    module.onStringConcatFactory(result, taintedArgs, recipe, constants.toArray(), recipeOffsets);
    // then
    verifyContextLookups(1);
    assertTainted(result, expected);
  }

  @TableTest({
    "scenario    | left | right",
    "null right  | ''   |      ",
    "empty right | ''   | ''   "
  })
  void onStringConcatNullOrEmpty(String left, String right) {
    // given
    String result = left + right;
    // when
    module.onStringConcat(left, right, result);
    // then
    verifyNoMoreMockInteractions();
  }

  @TableTest({
    "scenario     | left | right",
    "null right   | 1    |      ",
    "string right | 3    | 4    "
  })
  void onStringConcatWithoutSpan(String left, String right) {
    // given
    doReturn(null).when(tracer).activeSpan();
    String result = left + right;
    // when
    module.onStringConcat(left, right, result);
    // then
    verifyActiveSpanCalls(1);
  }

  @TableTest({
    "scenario                 | left      | right     | expected          ",
    "untainted, null right    | 123       |           | 123null           ",
    "untainted                | 123       | 456       | 123456            ",
    "tainted left, null right | ==>123<== |           | ==>123<==null     ",
    "tainted left             | ==>123<== | 456       | ==>123<==456      ",
    "tainted right            | 123       | ==>456<== | 123==>456<==      ",
    "both tainted             | ==>123<== | ==>456<== | ==>123<====>456<=="
  })
  void onStringConcat(String left, String right, String expected) {
    // given
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    String taintedLeft = hold(addFromTaintFormat(taintedObjects, left));
    String taintedRight = hold(addFromTaintFormat(taintedObjects, right));
    // and
    String result = getStringFromTaintFormat(expected);
    hold(expected);
    // when
    module.onStringConcat(taintedLeft, taintedRight, expected);
    // then
    verifyContextLookups(1);
    // the module gets the taint formatted string as result, so the unmarked one is never tainted
    assertNull(taintedObjects.get(result));
  }

  @TableTest({
    "scenario    | self        | beginIndex | endIndex",
    "empty       | ''          | 0          | 0       ",
    "null        |             | 0          | 0       ",
    "not changed | not_changed | 0          | 11      "
  })
  void onStringSubSequenceNullEmptyOrNotChanged(String self, int beginIndex, int endIndex) {
    // given
    String result = self == null ? null : self.substring(beginIndex, endIndex);
    // when
    module.onStringSubSequence(self, beginIndex, endIndex, result);
    // then
    verifyNoMoreMockInteractions();
  }

  @TableTest({
    "scenario  | self | beginIndex | endIndex | mockCalls",
    "empty     | ''   | 0          | 0        | 0        ",
    "null      |      | 0          | 0        | 0        ",
    "substring | 123  | 1          | 2        | 1        "
  })
  void onStringSubSequenceWithoutSpan(String self, int beginIndex, int endIndex, int mockCalls) {
    // given
    doReturn(null).when(tracer).activeSpan();
    String result = self == null ? null : self.substring(beginIndex, endIndex);
    // when
    module.onStringSubSequence(self, beginIndex, endIndex, result);
    // then
    verifyActiveSpanCalls(mockCalls);
  }

  @TableTest({
      "scenario                       | type           | self                    | "
      + "beginIndex | endIndex | expected             ",
      "fully tainted [0, 4)           | STRING         | ==>0123<==              | 0     "
      + "     | 4        | ==>0123<==           ",
      "tainted middle [0, 5)          | STRING         | 0123==>456<==78         | 0     "
      + "     | 5        | 0123==>4<==          ",
      "two ranges [0, 8)              | STRING         | 01==>234<==5==>678<==90 | 0     "
      + "     | 8        | 01==>234<==5==>67<== ",
      "fully tainted [0, 3)           | STRING         | ==>0123<==              | 0     "
      + "     | 3        | ==>012<==            ",
      "fully tainted [1, 4)           | STRING         | ==>0123<==              | 1     "
      + "     | 4        | ==>123<==            ",
      "fully tainted [1, 3)           | STRING         | ==>0123<==              | 1     "
      + "     | 3        | ==>12<==             ",
      "tainted middle [1, 8)          | STRING         | 0123==>456<==78         | 1     "
      + "     | 8        | 123==>456<==7        ",
      "tainted middle [0, 4)          | STRING         | 0123==>456<==78         | 0     "
      + "     | 4        | 0123                 ",
      "tainted middle [7, 9)          | STRING         | 0123==>456<==78         | 7     "
      + "     | 9        | 78                   ",
      "tainted middle [1, 5)          | STRING         | 0123==>456<==78         | 1     "
      + "     | 5        | 123==>4<==           ",
      "tainted middle [1, 6)          | STRING         | 0123==>456<==78         | 1     "
      + "     | 6        | 123==>45<==          ",
      "tainted middle [4, 7)          | STRING         | 0123==>456<==78         | 4     "
      + "     | 7        | ==>456<==            ",
      "tainted middle [6, 8)          | STRING         | 0123==>456<==78         | 6     "
      + "     | 8        | ==>6<==7             ",
      "tainted middle [5, 8)          | STRING         | 0123==>456<==78         | 5     "
      + "     | 8        | ==>56<==7            ",
      "tainted middle [4, 6)          | STRING         | 0123==>456<==78         | 4     "
      + "     | 6        | ==>45<==             ",
      "two ranges [1, 10)             | STRING         | 01==>234<==5==>678<==90 | 1     "
      + "     | 10       | 1==>234<==5==>678<==9",
      "two ranges [1, 2)              | STRING         | 01==>234<==5==>678<==90 | 1     "
      + "     | 2        | 1                    ",
      "two ranges [5, 6)              | STRING         | 01==>234<==5==>678<==90 | 5     "
      + "     | 6        | 5                    ",
      "two ranges [9, 10)             | STRING         | 01==>234<==5==>678<==90 | 9     "
      + "     | 10       | 9                    ",
      "two ranges [1, 4)              | STRING         | 01==>234<==5==>678<==90 | 1     "
      + "     | 4        | 1==>23<==            ",
      "two ranges [2, 4)              | STRING         | 01==>234<==5==>678<==90 | 2     "
      + "     | 4        | ==>23<==             ",
      "two ranges [2, 5)              | STRING         | 01==>234<==5==>678<==90 | 2     "
      + "     | 5        | ==>234<==            ",
      "two ranges [1, 8)              | STRING         | 01==>234<==5==>678<==90 | 1     "
      + "     | 8        | 1==>234<==5==>67<==  ",
      "two ranges [2, 8)              | STRING         | 01==>234<==5==>678<==90 | 2     "
      + "     | 8        | ==>234<==5==>67<==   ",
      "two ranges [2, 9)              | STRING         | 01==>234<==5==>678<==90 | 2     "
      + "     | 9        | ==>234<==5==>678<==  ",
      "two ranges [5, 8)              | STRING         | 01==>234<==5==>678<==90 | 5     "
      + "     | 8        | 5==>67<==            ",
      "two ranges [6, 8)              | STRING         | 01==>234<==5==>678<==90 | 6     "
      + "     | 8        | ==>67<==             ",
      "two ranges [6, 9)              | STRING         | 01==>234<==5==>678<==90 | 6     "
      + "     | 9        | ==>678<==            ",
      "two ranges [4, 9)              | STRING         | 01==>234<==5==>678<==90 | 4     "
      + "     | 9        | ==>4<==5==>678<==    ",
      "two ranges [4, 8)              | STRING         | 01==>234<==5==>678<==90 | 4     "
      + "     | 8        | ==>4<==5==>67<==     ",
      "builder, fully tainted [0, 4)  | STRING_BUILDER | ==>0123<==              | 0     "
      + "     | 4        | ==>0123<==           ",
      "builder, tainted middle [0, 5) | STRING_BUILDER | 0123==>456<==78         | 0     "
      + "     | 5        | 0123==>4<==          ",
      "builder, two ranges [0, 8)     | STRING_BUILDER | 01==>234<==5==>678<==90 | 0     "
      + "     | 8        | 01==>234<==5==>67<== ",
      "builder, tainted middle [4, 6) | STRING_BUILDER | 0123==>456<==78         | 4     "
      + "     | 6        | ==>45<==             ",
      "builder, two ranges [4, 8)     | STRING_BUILDER | 01==>234<==5==>678<==90 | 4     "
      + "     | 8        | ==>4<==5==>67<==     ",
      "buffer, fully tainted [0, 4)   | STRING_BUFFER  | ==>0123<==              | 0     "
      + "     | 4        | ==>0123<==           ",
      "buffer, tainted middle [0, 5)  | STRING_BUFFER  | 0123==>456<==78         | 0     "
      + "     | 5        | 0123==>4<==          ",
      "buffer, two ranges [0, 8)      | STRING_BUFFER  | 01==>234<==5==>678<==90 | 0     "
      + "     | 8        | 01==>234<==5==>67<== ",
      "buffer, tainted middle [4, 6)  | STRING_BUFFER  | 0123==>456<==78         | 4     "
      + "     | 6        | ==>45<==             ",
      "buffer, two ranges [4, 8)      | STRING_BUFFER  | 01==>234<==5==>678<==90 | 4     "
      + "     | 8        | ==>4<==5==>67<==     "
  })
  void onStringSubSequence(
      CharSequenceType type,
      String self,
      int beginIndex,
      int endIndex,
      String expected
  ) {
    // given
    CharSequence taintedSelf = hold(taintedCharSequence(type, self));
    // and
    String result = getStringFromTaintFormat(expected);
    hold(expected);
    // when
    module.onStringSubSequence(taintedSelf, beginIndex, endIndex, result);
    // then
    assertEquals(
        getStringFromTaintFormat(taintedSelf.toString()).substring(beginIndex, endIndex),
        result
    );
    verifyContextLookups(1);
    assertTainted(result, expected);
  }

  @TableTest({
    "scenario                 | delimiter | elements  ",
    "null delimiter           |           | [123, 456]",
    "null elements            | ''        |           ",
    "null delimiter, elements |           |           "
  })
  void onStringJoinWithoutNullDelimiterOrElements(String delimiter, List<String> elements) {
    assertThrows(NullPointerException.class, () -> String.join(delimiter, elements));
  }

  @TableTest({
      "scenario                                | delimiterType  | delimiter | "
      + "elementsType   | elements   | mockCalls",
      "empty delimiter                         | STRING         | ''        | STRING     "
      + "    | [123, 456] | 1        ",
      "delimiter                               | STRING         | -         | STRING     "
      + "    | [123, 456] | 1        ",
      "empty delimiter, no elements            | STRING         | ''        | STRING     "
      + "    | []         | 0        ",
      "delimiter, no elements                  | STRING         | -         | STRING     "
      + "    | []         | 0        ",
      "empty delimiter, builder elements       | STRING         | ''        | STRING_"
      + "BUILDER | [123, 456] | 1        ",
      "delimiter, builder elements             | STRING         | -         | STRING_"
      + "BUILDER | [123, 456] | 1        ",
      "empty builder delimiter                 | STRING_BUILDER | ''        | STRING     "
      + "    | [123, 456] | 1        ",
      "builder delimiter                       | STRING_BUILDER | -         | STRING     "
      + "    | [123, 456] | 1        ",
      "empty builder delimiter, no elements    | STRING_BUILDER | ''        | STRING     "
      + "    | []         | 0        ",
      "builder delimiter, no elements          | STRING_BUILDER | -         | STRING     "
      + "    | []         | 0        ",
      "empty builder delimiter, builder elems. | STRING_BUILDER | ''        | STRING_"
      + "BUILDER | [123, 456] | 1        ",
      "builder delimiter, builder elements     | STRING_BUILDER | -         | STRING_"
      + "BUILDER | [123, 456] | 1        "
  })
  void onStringJoinWithoutSpan(
      CharSequenceType delimiterType,
      String delimiter,
      CharSequenceType elementsType,
      List<String> elements,
      int mockCalls
  ) {
    // given
    doReturn(null).when(tracer).activeSpan();
    CharSequence delimiterSequence = delimiterType.create(delimiter);
    CharSequence[] elementSequences = new CharSequence[elements.size()];
    for (int index = 0; index < elementSequences.length; index++) {
      elementSequences[index] = elementsType.create(elements.get(index));
    }
    String result = String.join(delimiterSequence, elementSequences);
    // when
    module.onStringJoin(result, delimiterSequence, elementSequences);
    // then
    verifyActiveSpanCalls(mockCalls);
  }

  /**
   * A {@value #NULL_ELEMENT} item of the {@code elements} column is a {@code null} element.
   */
  @TableTest({
      "scenario                                | delimiterType  | delimiter     | "
      + "elementsType   | elements                                                         "
      + "                                        | expected                                "
      + "                                                              ",
      "tainted elements and null               | STRING         | ' '           | STRING "
      + "        | [==>Hello<==, null, ==>World<==]                                        "
      + "                                 | '==>Hello<== null ==>World<=='                 "
      + "                                                       ",
      "mixed elements and null                 | STRING         | ' '           | STRING "
      + "        | [==>Hello<==, null, a, ==>b<==, c]                                      "
      + "                                 | '==>Hello<== null a ==>b<== c'                 "
      + "                                                       ",
      "empty delimiter                         | STRING         | ''            | STRING "
      + "        | [0==>12<==3, 456, 7==>89<==]                                            "
      + "                                 | 0==>12<==34567==>89<==                         "
      + "                                                       ",
      "delimiter                               | STRING         | -             | STRING "
      + "        | [0==>12<==3, 456, 7==>89<==]                                            "
      + "                                 | 0==>12<==3-456-7==>89<==                       "
      + "                                                       ",
      "builder elements                        | STRING         | -             | STRING_"
      + "BUILDER | [0==>12<==3, 456, 7==>89<==]                                            "
      + "                                 | 0==>12<==3-456-7==>89<==                       "
      + "                                                       ",
      "builder delimiter                       | STRING_BUILDER | -             | STRING "
      + "        | [0==>12<==3, 456, 7==>89<==]                                            "
      + "                                 | 0==>12<==3-456-7==>89<==                       "
      + "                                                       ",
      "builder delimiter and elements          | STRING_BUILDER | -             | STRING_"
      + "BUILDER | [0==>12<==3, 456, 7==>89<==]                                            "
      + "                                 | 0==>12<==3-456-7==>89<==                       "
      + "                                                       ",
      "untainted                               | STRING         | -             | STRING "
      + "        | [0123, 456, 789]                                                        "
      + "                                 | 0123-456-789                                   "
      + "                                                       ",
      "tainted delimiter                       | STRING         | ==>TAINTED<== | STRING "
      + "        | [0123, 456, 789]                                                        "
      + "                                 | 0123==>TAINTED<==456==>TAINTED<==789           "
      + "                                                       ",
      "untainted and null                      | STRING         | ', '          | STRING "
      + "        | [untainted, null]                                                       "
      + "                                 | 'untainted, null'                              "
      + "                                                       ",
      "two untainted                           | STRING         | ', '          | STRING "
      + "        | [untainted, another]                                                    "
      + "                                 | 'untainted, another'                           "
      + "                                                       ",
      "partially tainted first                 | STRING         | ', '          | STRING "
      + "        | [stringParam==>taintedString<==, another]                               "
      + "                                 | 'stringParam==>taintedString<==, another'      "
      + "                                                       ",
      "partially tainted first and null        | STRING         | ', '          | STRING "
      + "        | [stringParam==>taintedString<==, null]                                  "
      + "                                 | 'stringParam==>taintedString<==, null'         "
      + "                                                       ",
      "tainted last                            | STRING         | ', '          | STRING "
      + "        | ['stringParam:another', ==>taintedString<==]                            "
      + "                                 | 'stringParam:another, ==>taintedString<=='     "
      + "                                                       ",
      "partially tainted first and tainted all | STRING         | ', '          | STRING "
      + "        | ['stringParam1,stringParam2,stringParam3:==>taintedString<==', "
      + "==>taintedString<==, ==>taintedString<==] | 'stringParam1,stringParam2,"
      + "stringParam3:==>taintedString<==, ==>taintedString<==, ==>taintedString<=='"
  })
  void onStringJoin(
      CharSequenceType delimiterType,
      String delimiter,
      CharSequenceType elementsType,
      List<String> elements,
      String expected
  ) {
    // given
    String result = getStringFromTaintFormat(expected);
    hold(expected);
    // and
    CharSequence taintedDelimiter = hold(taintedCharSequence(delimiterType, delimiter));
    // and
    CharSequence[] taintedElements = new CharSequence[elements.size()];
    for (int index = 0; index < taintedElements.length; index++) {
      String element = elements.get(index);
      taintedElements[index] = hold(
          NULL_ELEMENT.equals(element) ? null : taintedCharSequence(elementsType, element)
      );
    }
    // when
    module.onStringJoin(result, taintedDelimiter, taintedElements);
    // then
    assertEquals(String.join(taintedDelimiter, taintedElements), result);
    verify(tracer).activeSpan();
    assertTainted(result, expected);
  }

  @TableTest({
    "scenario          | self | count | expected",
    "empty             | ''   | 1     | ''      ",
    "zero count        | abc  | 0     | ''      ",
    "null              |      | 1     | ''      ",
    "null, zero count  |      | 0     | ''      ",
    "single repetition | abc  | 1     | abc     "
  })
  void onStringRepeatThatCanNotBeTainted(String self, int count, String expected) {
    // when
    module.onStringRepeat(self, count, repeatResult(self, expected));
    // then
    verifyNoMoreMockInteractions();
  }

  @TableTest({
    "scenario          | self | count | expected | mockCalls",
    "empty, zero count | ''   | 0     | ''       | 0        ",
    "null, zero count  |      | 0     | ''       | 0        ",
    "empty             | ''   | 1     | ''       | 0        ",
    "null              |      | 1     | ''       | 0        ",
    "single repetition | abc  | 1     | abc      | 0        ",
    "two repetitions   | abc  | 2     | abcabc   | 1        "
  })
  void onStringRepeatWithoutSpan(String self, int count, String expected, int mockCalls) {
    // given
    doReturn(null).when(tracer).activeSpan();
    // when
    module.onStringRepeat(self, count, repeatResult(self, expected));
    // then
    verifyActiveSpanCalls(mockCalls);
  }

  @TableTest({
    "scenario        | self              | count | expected                          ",
    "untainted       | abc               | 2     | abcabc                            ",
    "fully tainted   | ==>b<==           | 2     | ==>b<====>b<==                    ",
    "tainted suffix  | aa==>b<==         | 2     | aa==>b<==aa==>b<==                ",
    "tainted prefix  | ==>b<==cc         | 2     | ==>b<==cc==>b<==cc                ",
    "tainted middle  | a==>b<==c         | 2     | a==>b<==ca==>b<==c                ",
    "multiple ranges | a==>b<==c==>d<==e | 2     | a==>b<==c==>d<==ea==>b<==c==>d<==e"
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
    verify(tracer).activeSpan();
    assertTainted(result, expected);
  }

  @Test
  void toUpperCaseForNullArguments() {
    assertDoesNotThrow(() -> module.onStringToUpperCase(null, null));
  }

  @Test
  void onStringToUpperCaseCallsIastRequestContext() {
    // given
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    String self = addFromTaintFormat(taintedObjects, "a==>123<==b");
    String result = self.toUpperCase();
    // when
    module.onStringToUpperCase(self, result);
    TaintedObject taintedObject = taintedObjects.get(result);
    // then
    verify(tracer).activeSpan();
    assertEquals("A==>123<==B", taintFormat(result, taintedObject.getRanges()));
  }

  @TableTest({
    "scenario        | testString  | expected   ",
    "tainted digits  | a==>123<==b | A==>123<==B",
    "tainted letters | a==>def<==b | A==>DEF<==B"
  })
  void toUpperCaseForNotEmptyStringCases(String testString, String expected) {
    // given
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    String self = addFromTaintFormat(taintedObjects, testString);
    String result = self.toUpperCase();
    // when
    module.onStringToUpperCase(self, result);
    TaintedObject taintedObject = taintedObjects.get(result);
    // then
    assertEquals(expected, taintFormat(result, taintedObject.getRanges()));
  }

  @TableTest({
      "scenario                                | testString                  | expected  "
      + "            | locale | lengthSelf | lengthResult | expectedRanges  ",
      "fully tainted                           | ==>ab<==                    | ==>AB<==  "
      + "            | en     | 2          | 2            | [[0, 2]]        ",
      "two ranges                              | a==>123<==b==>123<==c       | "
      + "A==>123<==B==>123<==C | en     | 9          | 9            | [[1, 3], [5, 3]]",
      "tainted digits                          | a==>123<==b                 | "
      + "A==>123<==B           | en     | 5          | 5            | [[1, 3]]        ",
      "tainted letters                         | a==>def<==b                 | "
      + "A==>DEF<==B           | en     | 5          | 5            | [[1, 3]]        ",
      "lithuanian dot removal                  | i̇̀==>def<==b                 | "
      + "ÌD==>EFB<==           | lt     | 7          | 6            | [[3, 3]]        ",
      "combining marks                         | i̇̀==>def<==b                 | "
      + "İ̀==>DEF<==B           | en     | 7          | 7            | [[3, 3]]        ",
      "combining marks, two ranges             | i̇̀==>def<==b==>def<==        | "
      + "İ̀==>DEF<==B==>DEF<==  | en     | 10         | 10           | [[3, 3], [7, 3]]",
      "lithuanian precomposed                  | Ì==>def<==b                 | "
      + "Ì==>DEF<==B           | lt     | 5          | 5            | [[1, 3]]        ",
      "lithuanian dot removal twice            | i̇̀i̇̀==>fff<==f123b            | "
      + "ÌÌFF==>FF1<==23B      | lt     | 14         | 12           | [[6, 3]]        ",
      "lithuanian dot removal, range lost      | i̇̀i̇̀i̇̀i̇̀EEEE==>fff<==           | "
      + "ÌÌÌÌEEEEFFF           | lt     | 19         | 15           | []              ",
      "lithuanian dot removal, last range kept | i̇̀i̇̀i̇̀i̇̀EEEE==>fff<==H==>GGG<== | "
      + "ÌÌÌÌEEEEFFFH==>GGG<== | lt     | 23         | 19           | [[16, 3]]       ",
      "lithuanian dot removal, range shifted   | i̇̀i̇̀i̇̀EEEE==>fffgggg<==        | "
      + "ÌÌÌEEEEFFF==>GGGG<==  | lt     | 20         | 17           | [[13, 4]]       "
  })
  void toUpperCaseCornerAndPathologicCases(
      String testString,
      String expected,
      String locale,
      int lengthSelf,
      int lengthResult,
      List<List<Integer>> expectedRanges
  ) {
    // given
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    String self = addFromTaintFormat(taintedObjects, testString);
    String result = self.toUpperCase(new Locale(locale));
    // when
    module.onStringToUpperCase(self, result);
    TaintedObject taintedObject = taintedObjects.get(result);
    // then
    assertCaseChange(
        self,
        result,
        taintedObject,
        expected,
        lengthSelf,
        lengthResult,
        expectedRanges
    );
  }

  @TableTest({
      "scenario                       | testString       | expected         | locale | "
      + "lengthSelf | lengthResult | expectedRanges",
      "tainted digits                 | A==>123<==B      | a==>123<==b      | en     | 5 "
      + "         | 5            | [[1, 3]]      ",
      "precomposed prefix             | ÌÌ==>123<==B     | ìì==>123<==b     | en     | 6 "
      + "         | 6            | [[2, 3]]      ",
      "lithuanian dot insertion       | ÌÌ==>123<==B     | i̇==>̀i̇<==̀123b     | lt     "
      + "| 6          | 10           | [[2, 3]]      ",
      "lithuanian dot insertion, more | ÌÌFFFF==>123<==B | i̇̀i̇̀==>fff<==f123b | lt     "
      + "| 10         | 14           | [[6, 3]]      ",
      "tainted precomposed            | A==>ÌÌÌ<==B      | a==>ììì<==b      | en     | 5 "
      + "         | 5            | [[1, 3]]      "
  })
  void toLowerCaseCornerAndPathologicCases(
      String testString,
      String expected,
      String locale,
      int lengthSelf,
      int lengthResult,
      List<List<Integer>> expectedRanges
  ) {
    // given
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    String self = addFromTaintFormat(taintedObjects, testString);
    String result = self.toLowerCase(new Locale(locale));
    // when
    module.onStringToLowerCase(self, result);
    TaintedObject taintedObject = taintedObjects.get(result);
    // then
    assertCaseChange(
        self,
        result,
        taintedObject,
        expected,
        lengthSelf,
        lengthResult,
        expectedRanges
    );
  }

  @TableTest({
    "scenario | type           | input     | expected ",
    "string   | STRING         | ==>123<== | ==>123<==",
    "builder  | STRING_BUILDER | ==>123<== | ==>123<==",
    "buffer   | STRING_BUFFER  | ==>123<== | ==>123<=="
  })
  void onStringConstructor(CharSequenceType type, String input, String expected) {
    // given
    CharSequence self = taintedCharSequence(type, input);
    String result = new String(self.toString());
    // when
    module.onStringConstructor(self, result);
    TaintedObject taintedObject = ctx.getTaintedObjects().get(result);
    // then
    verify(tracer).activeSpan();
    assertEquals(expected, taintFormat(result, taintedObject.getRanges()));
  }

  @TableTest({
    "scenario | type           | input | expected",
    "string   | STRING         | ''    | ''      ",
    "builder  | STRING_BUILDER | ''    | ''      ",
    "buffer   | STRING_BUFFER  | ''    | ''      "
  })
  void onStringConstructorEmpty(CharSequenceType type, String input, String expected) {
    // given
    CharSequence self = taintedCharSequence(type, input);
    String result = new String(self.toString());
    // when
    module.onStringConstructor(self, result);
    // then
    assertNull(ctx.getTaintedObjects().get(result));
    assertEquals(expected, result);
  }

  @Test
  void trimAndMakeSureIastRequestContextIsCalled() {
    // given
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    String self = addFromTaintFormat(taintedObjects, "==>123<==   ");
    String result = self.trim();
    // when
    module.onStringTrim(self, result);
    TaintedObject taintedObject = taintedObjects.get(result);
    // then
    verify(tracer).activeSpan();
    assertEquals("==>123<==", taintFormat(result, taintedObject.getRanges()));
  }

  @TableTest({
      "scenario                              | testString                                "
      + "                     | expected             ",
      "blank ranges around two ranges        | ' ==>   <== ==>   <== ==>456<== ==>ABC<== "
      + "==>   <== ==>   <==' | '==>456<== ==>ABC<=='",
      "blank ranges around one range         | ' ==>   <== ==>   <== ==>456<== ==>   <== "
      + "==>   <=='           | ==>456<==            ",
      "blank ranges, trailing space          | ' ==>   <== ==>   <== ==>456<== ==>   <== "
      + "'                    | ==>456<==            ",
      "leading blank ranges, trailing space  | ' ==>   <== ==>   <== ==>456<== '         "
      + "                     | ==>456<==            ",
      "leading blank ranges                  | '==>   <== ==>   <== ==>456<== '          "
      + "                     | ==>456<==            ",
      "two ranges, trailing space            | '==>ABC<==123==>456<== '                  "
      + "                     | ==>ABC<==123==>456<==",
      "trailing blank range after untainted  | '==>ABC<==123   ==>   <== '               "
      + "                     | ==>ABC<==123         ",
      "trailing blank range, trailing space  | '==>ABC<==   ==>   <== '                  "
      + "                     | ==>ABC<==            ",
      "trailing blank range                  | '==>ABC<==   ==>   <=='                   "
      + "                     | ==>ABC<==            ",
      "leading blank range, untainted prefix | ' ==>   <== 789==>456<== '                "
      + "                     | 789==>456<==         ",
      "leading blank range, untainted        | '==>   <== 789==>456<== '                 "
      + "                     | 789==>456<==         ",
      "leading blank range, trailing space   | '==>   <== ==>456<== '                    "
      + "                     | ==>456<==            ",
      "leading blank range                   | '==>   <== ==>456<=='                     "
      + "                     | ==>456<==            ",
      "adjacent blank range                  | '==>   <====>456<=='                      "
      + "                     | ==>456<==            ",
      "nothing to trim                       | ==>123<==                                 "
      + "                     | ==>123<==            ",
      "leading spaces                        | '   ==>123<=='                            "
      + "                     | ==>123<==            ",
      "trailing spaces                       | '==>123<==   '                            "
      + "                     | ==>123<==            "
  })
  void trimForNotEmptyStringCases(String testString, String expected) {
    // given
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    String self = addFromTaintFormat(taintedObjects, testString);
    String result = self.trim();
    // when
    module.onStringTrim(self, result);
    TaintedObject taintedObject = taintedObjects.get(result);
    // then
    assertEquals(expected, taintFormat(result, taintedObject.getRanges()));
  }

  @TableTest({
    "scenario              | testString              | expected",
    "blank range           | ' ==>   <== '           | ''      ",
    "empty                 | ''                      | ''      ",
    "two blank ranges      | ' ==>   <== ==>   <== ' | ''      ",
    "only blank ranges     | '==>   <== ==>   <=='   | ''      ",
    "untainted             | 123                     | 123     ",
    "untainted with spaces | ' 123 '                 | 123     "
  })
  void trimForEmptyStringCases(String testString, String expected) {
    // given
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    String self = addFromTaintFormat(taintedObjects, testString);
    String result = self.trim();
    // when
    module.onStringTrim(self, result);
    // then
    assertNull(taintedObjects.get(result));
    assertEquals(expected, result);
  }

  /**
   * The {@code argsTainted} items are strings in taint format, or {@code double(value)}, {@code
   * date(yyyy.MM.dd)} and {@code time(HH:mm ss)} for the other argument types. A {@code \\n} in
   * {@code expectedTainted} stands for a new line. In tainted formats, each placeholder generates a
   * separate range.
   */
  @TableTest({
      "scenario                                               | formatTainted            "
      + "     | argsTainted                   | expectedTainted                            "
      + "     ",
      "no placeholder                                         | Hello World!             "
      + "     | []                            | Hello World!                               "
      + "     ",
      "untainted args                                         | '%s %s'                  "
      + "     | [Hello, World!]               | Hello World!                               "
      + "     ",
      "tainted args                                           | '%s %s'                  "
      + "     | [He==>ll<==o, World==>!<==]   | He==>ll<==o World==>!<==                   "
      + "     ",
      "tainted format                                         | He==>ll<==o %s           "
      + "     | [World==>!<==]                | He==>ll<==o World==>!<==                   "
      + "     ",
      "limiting width                                         | Hello %.6s               "
      + "     | [Wor==>ld!!!<==]              | Hello ==>World!<==                         "
      + "     ",
      "padding left                                           | Hello %10s               "
      + "     | [Wor==>ld!<==]                | 'Hello ==>    World!<=='                   "
      + "     ",
      "padding right                                          | Hello %-10s              "
      + "     | [Wor==>ld!<==]                | 'Hello ==>World!    <=='                   "
      + "     ",
      "indexed arguments                                      | '%2$s %1$s'              "
      + "     | [World==>!<==, He==>ll<==o]   | He==>ll<==o World==>!<==                   "
      + "     ",
      "mixed indexed arguments                                | '%s %3$s%s'              "
      + "     | [He==>ll<==o, ld==>!<==, Wor] | He==>ll<==o World==>!<==                   "
      + "     ",
      "numeric                                                | I have %+.4f$            "
      + "     | [double(23.5)]                | I have ==>+23.5000<==$                     "
      + "     ",
      "date                                                   | The date is "
      + "%1$td/%1$tm/%1$ty | [date(2012.11.23)]            | The date is "
      + "==>23<==/==>11<==/==>12<==          ",
      "time                                                   | The time is %tT          "
      + "     | ['time(12:00 00)']            | The time is ==>12:00:00<==                 "
      + "     ",
      "extra args                                             | Tainted not used %s      "
      + "     | [He==>ll<==o, World==>!<==]   | Tainted not used He==>ll<==o               "
      + "     ",
      "tainted placeholder, untainted parameter               | Hello ==>%s<==           "
      + "     | [World!]                      | Hello ==>World!<==                         "
      + "     ",
      "tainted placeholder (2), untainted parameter           | He==>llo %s!<==          "
      + "     | [World]                       | He==>llo <====>World<====>!<==             "
      + "     ",
      "tainted placeholder (3), mixing with tainted parameter | He==>llo %s!<==          "
      + "     | [W==>or<==ld]                 | He==>llo <==W==>or<==ld==>!<==             "
      + "     ",
      "line separator                                         | Hello %n %n %s!%n        "
      + "     | [W==>or<==ld]                 | 'Hello \\n \\n W==>or<==ld!\\n'            "
      + "     ",
      "percent character                                      | Hello %% %% %s!%%        "
      + "     | [W==>or<==ld]                 | Hello % % W==>or<==ld!%                    "
      + "     ",
      "line separator in tainted format                       | ==>Hello %n %s!<==       "
      + "     | [World]                       | '==>Hello <====>\\n<====> "
      + "<====>World<====>!<=='",
      "percent in tainted format                              | ==>Hello %% %s!<==       "
      + "     | [World]                       | ==>Hello <====>%<====> <====>World<====>!"
      + "<==    "
  })
  void onStringFormat(String formatTainted, List<String> argsTainted, String expectedTainted)
      throws ParseException {
    // given
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    String format = addFromTaintFormat(taintedObjects, formatTainted);
    Object[] args = new Object[argsTainted.size()];
    for (int index = 0; index < args.length; index++) {
      args[index] = hold(taint(taintedObjects, formatArgument(argsTainted.get(index))));
    }
    String formatted = String.format(format, args);
    String expectedWithNewLines = unescape(expectedTainted);
    String expected = getStringFromTaintFormat(expectedWithNewLines);
    // validate expectation is OK
    assertEquals(expected, formatted);
    // when
    module.onStringFormat(format, args, formatted);
    // then
    assertTaintFormat(formatted, expectedWithNewLines);
  }

  /**
   * The {@code argsTainted} items use the notation of {@link #onStringFormat}. A {@code {index}} in
   * {@code expectedTainted} stands for the string value of the argument at that index.
   */
  @TableTest({
    "scenario       | literals          | argsTainted                 | expectedTainted         ",
    "no args        | ['Hello World!']  | []                          | Hello World!            ",
    "untainted args | ['', ' ', '']     | [Hello, World!]             | Hello World!            ",
    "tainted args   | ['', ' ', '']     | [He==>ll<==o, World==>!<==] | He==>ll<==o World==>!<==",
    "no args again  | ['Hello World!']  | []                          | Hello World!            ",
    "date           | ['Today is ', ''] | [date(2012.11.23)]          | 'Today is ==>{0}<=='    ",
    "extra args     | ['', '']          | [He==>ll<==o, World==>!<==] | He==>ll<==o             "
  })
  void onStringFormatLiterals(
      List<String> literals,
      List<String> argsTainted,
      String expectedTainted
  ) throws ParseException {
    // given
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    Object[] args = new Object[argsTainted.size()];
    String expectedWithValues = expectedTainted;
    for (int index = 0; index < args.length; index++) {
      args[index] = hold(taint(taintedObjects, formatArgument(argsTainted.get(index))));
      expectedWithValues = expectedWithValues.replace(
          "{" + index + "}",
          String.valueOf(args[index])
      );
    }
    String expected = getStringFromTaintFormat(expectedWithValues);
    // when
    module.onStringFormat(literals, args, expected);
    // then
    assertTaintFormat(expected, expectedWithValues);
  }

  @TableTest({
      "scenario               | testString                   | regexp | "
      + "expectedTaintedArray                  ",
      "no split               | test                         | ' '    | [test]           "
      + "                     ",
      "no split, tainted      | ==>test<==                   | ' '    | [==>test<==]     "
      + "                     ",
      "no split, partially    | t==>es<==t                   | ' '    | [t==>es<==t]     "
      + "                     ",
      "untainted              | testing the test             | ' '    | [testing, the, "
      + "test]                  ",
      "fully tainted          | ==>testing the test<==       | ' '    | [==>testing<==, "
      + "==>the<==, ==>test<==]",
      "tainted first          | ==>testing<== the test       | ' '    | [==>testing<==, "
      + "==>the<==, ==>test<==]",
      "tainted last two       | testing ==>the test<==       | ' '    | [==>testing<==, "
      + "==>the<==, ==>test<==]",
      "tainted first and last | ==>testing<== the ==>test<== | ' '    | [==>testing<==, "
      + "==>the<==, ==>test<==]"
  })
  void onSplit(String testString, String regexp, String[] expectedTaintedArray) {
    // given
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    String self = addFromTaintFormat(taintedObjects, testString);
    String[] result = self.split(regexp);
    assertEquals(expectedTaintedArray.length, result.length);
    for (int index = 0; index < expectedTaintedArray.length; index++) {
      assertEquals(getStringFromTaintFormat(expectedTaintedArray[index]), result[index]);
    }
    // when
    module.onSplit(self, result);
    // then
    for (int index = 0; index < expectedTaintedArray.length; index++) {
      assertTaintFormat(result[index], expectedTaintedArray[index]);
    }
  }

  @TableTest({
      "scenario                        | trailing | testString                           "
      + "                           | expected                                  ",
      "strip                           | false    | '   ==>123<==   '                    "
      + "                           | ==>123<==                                 ",
      "strip leading                   | false    | '   ==>123<==   '                    "
      + "                           | '==>123<==   '                            ",
      "strip trailing                  | true     | '   ==>123<==   '                    "
      + "                           | '   ==>123<=='                            ",
      "strip blank ranges              | false    | ' ==>   <== ==>   <== ==>456<== "
      + "==>ABC<== ==>   <== ==>   <== ' | '==>456<== ==>ABC<=='                     ",
      "strip leading blank ranges      | false    | ' ==>   <== ==>   <== ==>456<== "
      + "==>ABC<== ==>   <== ==>   <== ' | '==>456<== ==>ABC<== ==>   <== ==>   <== '",
      "strip trailing blank ranges     | true     | ' ==>   <== ==>   <== ==>456<== "
      + "==>ABC<== ==>   <== ==>   <== ' | ' ==>   <== ==>   <== ==>456<== ==>ABC<=='",
      "strip again                     | false    | '   ==>123<==   '                    "
      + "                           | ==>123<==                                 ",
      "strip leading again             | false    | '   ==>123<==   '                    "
      + "                           | '==>123<==   '                            ",
      "strip trailing again            | true     | '   ==>123<==   '                    "
      + "                           | '   ==>123<=='                            ",
      "strip inside range              | false    | '==>   123   <=='                    "
      + "                           | ==>123<==                                 ",
      "strip leading inside range      | false    | '==>   123   <=='                    "
      + "                           | '==>123   <=='                            ",
      "strip trailing inside range     | true     | '==>   123   <=='                    "
      + "                           | '==>   123<=='                            ",
      "strip around untainted          | false    | '   a==> b <==c   '                  "
      + "                           | 'a==> b <==c'                             ",
      "strip leading around untainted  | false    | '   a==> b <==c   '                  "
      + "                           | 'a==> b <==c   '                          ",
      "strip trailing around untainted | true     | '   a==> b <==c   '                  "
      + "                           | '   a==> b <==c'                          "
  })
  void stripAndMakeSureIastRequestContextIsCalled(
      boolean trailing,
      String testString,
      String expected
  ) {
    // given
    String self = hold(addFromTaintFormat(ctx.getTaintedObjects(), testString));
    // and
    String result = getStringFromTaintFormat(expected);
    hold(expected);
    // when
    module.onStringStrip(self, result, trailing);
    // then
    verify(tracer).activeSpan();
    assertTainted(result, expected);
  }

  @TableTest({
    "scenario              | trailing | testString    | expected",
    "blank range           | false    | ' ==>   <== ' | ''      ",
    "blank range again     | false    | ' ==>   <== ' | ''      ",
    "blank range, trailing | true     | ' ==>   <== ' | ''      ",
    "empty                 | false    | ''            | ''      ",
    "empty again           | false    | ''            | ''      ",
    "empty, trailing       | true     | ''            | ''      "
  })
  void stripForEmptyStringCases(boolean trailing, String testString, String expected) {
    // given
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    String self = hold(addFromTaintFormat(taintedObjects, testString));
    // and
    String result = getStringFromTaintFormat(expected);
    hold(expected);
    // when
    module.onStringStrip(self, result, trailing);
    // then
    verify(tracer, never()).activeSpan();
    assertNull(taintedObjects.get(result));
    assertEquals(expected, result);
  }

  /**
   * {@code \\r} and {@code \\n} in the strings stand for line breaks.
   */
  @TableTest({
      "scenario                     | indentation | testString                         | "
      + "expected                       ",
      "indent                       | 4           | '==>123<==\\n12==>3<=='            | "
      + "'    ==>123<==\\n    12==>3<=='",
      "indent, CRLF                 | 4           | '==>123<==\\r\\n12==>3<=='         | "
      + "'    ==>123<==\\n    12==>3<=='",
      "indent, range across lines   | 4           | '==>123\\n1<==2==>3<=='            | "
      + "'    ==>123\\n    1<==2==>3<=='",
      "indent, range across CRLF    | 4           | '==>123\\r\\n1<==2==>3<=='         | "
      + "'    ==>123\\n    1<==2==>3<=='",
      "no indent, CRLF              | 0           | '==>123<==\\r\\n==>123<=='         | "
      + "'==>123<==\\n==>123<=='        ",
      "no indent, range across CRLF | 0           | '==>123\\r\\n<====>123<=='         | "
      + "'==>123\\n<====>123<=='        ",
      "no indent, CR                | 0           | '==>123<==\\r==>123<=='            | "
      + "'==>123<==\\n==>123<=='        ",
      "no indent, range across CR   | 0           | '==>123\\r<====>123<=='            | "
      + "'==>123\\n<====>123<=='        ",
      "outdent                      | -4          | '    ==>123<==\\n    12==>3<=='    | "
      + "'==>123<==\\n12==>3<=='        ",
      "outdent, CRLF                | -4          | '    ==>123<==\\r\\n    12==>3<==' | "
      + "'==>123<==\\n12==>3<=='        ",
      "outdent, range across lines  | -4          | '    ==>123\\n    1<==2==>3<=='    | "
      + "'==>123\\n1<==2==>3<=='        ",
      "outdent, range across CRLF   | -4          | '    ==>123\\r\\n    1<==2==>3<==' | "
      + "'==>123\\n1<==2==>3<=='        "
  })
  void indentAndMakeSureIastRequestContextIsCalled(
      int indentation,
      String testString,
      String expected
  ) {
    // given
    String expectedWithLineBreaks = unescape(expected);
    String self = hold(addFromTaintFormat(ctx.getTaintedObjects(), unescape(testString)));
    // and
    String result = getStringFromTaintFormat(expectedWithLineBreaks);
    hold(expectedWithLineBreaks);
    // when
    module.onIndent(self, indentation, result);
    // then
    verify(tracer).activeSpan();
    assertTainted(result, expectedWithLineBreaks);
  }

  @TableTest({
    "scenario          | testString     | oldChar | newChar | expected      ",
    "letters           | ==>masquita<== | a       | o       | ==>mosquito<==",
    "only replaced     | ==>___<==      | _       | -       | ==>---<==     ",
    "single occurrence | ==>my_input<== | _       | -       | ==>my-input<=="
  })
  void replaceWithASingleCharAndMakeSureIastRequestContextIsCalled(
      String testString,
      char oldChar,
      char newChar,
      String expected
  ) {
    // given
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    String self = addFromTaintFormat(taintedObjects, testString);
    String result = self.replace(oldChar, newChar);
    // when
    module.onStringReplace(self, oldChar, newChar, result);
    TaintedObject taintedObject = taintedObjects.get(result);
    // then
    verify(tracer).activeSpan();
    assertEquals(expected, taintFormat(result, taintedObject.getRanges()));
  }

  @TableTest({
      "scenario                       | testString                                 | "
      + "oldCharSeq | newCharSeq | expected                                ",
      "fully tainted                  | ==>masquita<==                             | as  "
      + "       | os         | ==>m<==os==>quita<==                    ",
      "no match                       | ==>masquita<==                             | os  "
      + "       | as         | ==>masquita<==                          ",
      "match outside ranges           | ==>m<==as==>qu<==i==>ta<==                 | as  "
      + "       | os         | ==>m<==os==>qu<==i==>ta<==              ",
      "longer replacement             | ==>my_input<==                             | in  "
      + "       | out        | ==>my_<==out==>put<==                   ",
      "shorter replacement            | ==>my_output<==                            | out "
      + "       | in         | ==>my_<==in==>put<==                    ",
      "single char replacement        | ==>my_input<==                             | _   "
      + "       | -          | ==>my<==-==>input<==                    ",
      "match at range start           | ==>my<==_==>input<==                       | in  "
      + "       | out        | ==>my<==_out==>put<==                   ",
      "match at range end             | ==>my_in<==p==>ut<==                       | in  "
      + "       | out        | ==>my_<==outp==>ut<==                   ",
      "match between ranges           | ==>my_<==in==>put<==                       | in  "
      + "       | out        | ==>my_<==out==>put<==                   ",
      "match across range end         | ==>my_i<==n==>put<==                       | in  "
      + "       | out        | ==>my_<==out==>put<==                   ",
      "match across range start       | ==>my_<==i==>nput<==                       | in  "
      + "       | out        | ==>my_<==out==>put<==                   ",
      "match across ranges            | ==>my_o<==u==>tput<==                      | out "
      + "       | in         | ==>my_<==in==>put<==                    ",
      "multiple matches across ranges | ==>my_o<==u==>tput<====>my_o<==u==>tput<== | out "
      + "       | in         | ==>my_<==in==>put<====>my_<==in==>put<==",
      "match covering ranges          | ==>my_o<==u==>tp<==ut                      | "
      + "output     | input      | ==>my_<==input                          ",
      "replacement with regex chars   | ==>my_input<==                             | _   "
      + "       | '/\\,.*+'  | '==>my<==/\\,.*+==>input<=='            ",
      "replacement with symbols       | ==>my_input<==                             | _   "
      + "       | '!?^&$#'   | '==>my<==!?^&$#==>input<=='             ",
      "replacement with brackets      | ==>my_input<==                             | _   "
      + "       | ')(][}{'   | '==>my<==)(][}{==>input<=='             "
  })
  void replaceWithACharSequenceNotTaintedAndMakeSureIastRequestContextIsCalled(
      String testString,
      String oldCharSeq,
      String newCharSeq,
      String expected
  ) {
    // given
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    String self = addFromTaintFormat(taintedObjects, testString);
    String originalReplace = self.replace(oldCharSeq, newCharSeq);
    // when
    String result = module.onStringReplace(self, oldCharSeq, newCharSeq);
    TaintedObject taintedObject = taintedObjects.get(result);
    // then
    verify(tracer).activeSpan();
    assertEquals(originalReplace, result);
    assertEquals(expected, taintFormat(result, taintedObject.getRanges()));
  }

  @TableTest({
      "scenario                       | testString                                 | "
      + "oldCharSeq | newCharSeq      | expected                                           "
      + " ",
      "fully tainted                  | ==>masquita<==                             | as  "
      + "       | ==>os<==        | ==>m<====>os<====>quita<==                          ",
      "no match                       | ==>masquita<==                             | os  "
      + "       | ==>as<==        | ==>masquita<==                                      ",
      "untainted self                 | masquita                                   | as  "
      + "       | ==>os<==        | m==>os<==quita                                      ",
      "match outside ranges           | ==>m<==as==>qu<==i==>ta<==                 | as  "
      + "       | ==>os<==        | ==>m<====>os<====>qu<==i==>ta<==                    ",
      "longer replacement             | ==>my_input<==                             | in  "
      + "       | ==>out<==       | ==>my_<====>out<====>put<==                         ",
      "shorter replacement            | ==>my_output<==                            | out "
      + "       | ==>in<==        | ==>my_<====>in<====>put<==                          ",
      "single char replacement        | ==>my_input<==                             | _   "
      + "       | ==>-<==         | ==>my<====>-<====>input<==                          ",
      "match at range start           | ==>my<==_==>input<==                       | in  "
      + "       | ==>out<==       | ==>my<==_==>out<====>put<==                         ",
      "match at range end             | ==>my_in<==p==>ut<==                       | in  "
      + "       | ==>out<==       | ==>my_<====>out<==p==>ut<==                         ",
      "match between ranges           | ==>my_<==in==>put<==                       | in  "
      + "       | ==>out<==       | ==>my_<====>out<====>put<==                         ",
      "match across range end         | ==>my_i<==n==>put<==                       | in  "
      + "       | ==>out<==       | ==>my_<====>out<====>put<==                         ",
      "match across range start       | ==>my_<==i==>nput<==                       | in  "
      + "       | ==>out<==       | ==>my_<====>out<====>put<==                         ",
      "match across ranges            | ==>my_o<==u==>tput<==                      | out "
      + "       | ==>in<==        | ==>my_<====>in<====>put<==                          ",
      "multiple matches across ranges | ==>my_o<==u==>tput<====>my_o<==u==>tput<== | out "
      + "       | ==>in<==        | ==>my_<====>in<====>put<====>my_<====>in<====>put<==",
      "match covering ranges          | ==>my_o<==u==>tp<==ut                      | "
      + "output     | ==>input<==     | ==>my_<====>input<==                               "
      + " ",
      "replacement with regex chars   | ==>my_input<==                             | _   "
      + "       | '==>/\\,.*+<==' | '==>my<====>/\\,.*+<====>input<=='                  ",
      "replacement with symbols       | ==>my_input<==                             | _   "
      + "       | '==>!?^&$#<=='  | '==>my<====>!?^&$#<====>input<=='                   ",
      "replacement with brackets      | ==>my_input<==                             | _   "
      + "       | '==>)(][}{<=='  | '==>my<====>)(][}{<====>input<=='                   "
  })
  void replaceWithACharSequenceTaintedAndMakeSureIastRequestContextIsCalled(
      String testString,
      String oldCharSeq,
      String newCharSeq,
      String expected
  ) {
    // given
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    String self = addFromTaintFormat(taintedObjects, testString);
    String inputTainted = addFromTaintFormat(taintedObjects, newCharSeq);
    String originalReplace = self.replace(oldCharSeq, inputTainted);
    // when
    String result = module.onStringReplace(self, oldCharSeq, inputTainted);
    TaintedObject taintedObject = taintedObjects.get(result);
    // then
    verify(tracer).activeSpan();
    assertEquals(originalReplace, result);
    assertEquals(expected, taintFormat(result, taintedObject.getRanges()));
  }

  @TableTest({
      "scenario                       | testString                                 | "
      + "regex  | replacement | numReplacements   | expected                               "
      + " ",
      "fully tainted                  | ==>masquita<==                             | as  "
      + "   | os          | Integer.MAX_VALUE | ==>m<==os==>quita<==                    ",
      "no match                       | ==>masquita<==                             | os  "
      + "   | as          | Integer.MAX_VALUE | ==>masquita<==                          ",
      "match outside ranges           | ==>m<==as==>qu<==i==>ta<==                 | as  "
      + "   | os          | Integer.MAX_VALUE | ==>m<==os==>qu<==i==>ta<==              ",
      "longer replacement             | ==>my_input<==                             | in  "
      + "   | out         | Integer.MAX_VALUE | ==>my_<==out==>put<==                   ",
      "shorter replacement            | ==>my_output<==                            | out "
      + "   | in          | Integer.MAX_VALUE | ==>my_<==in==>put<==                    ",
      "single char replacement        | ==>my_input<==                             | _   "
      + "   | -           | Integer.MAX_VALUE | ==>my<==-==>input<==                    ",
      "match at range start           | ==>my<==_==>input<==                       | in  "
      + "   | out         | Integer.MAX_VALUE | ==>my<==_out==>put<==                   ",
      "match at range end             | ==>my_in<==p==>ut<==                       | in  "
      + "   | out         | Integer.MAX_VALUE | ==>my_<==outp==>ut<==                   ",
      "match between ranges           | ==>my_<==in==>put<==                       | in  "
      + "   | out         | Integer.MAX_VALUE | ==>my_<==out==>put<==                   ",
      "match across range end         | ==>my_i<==n==>put<==                       | in  "
      + "   | out         | Integer.MAX_VALUE | ==>my_<==out==>put<==                   ",
      "match across range start       | ==>my_<==i==>nput<==                       | in  "
      + "   | out         | Integer.MAX_VALUE | ==>my_<==out==>put<==                   ",
      "match across ranges            | ==>my_o<==u==>tput<==                      | out "
      + "   | in          | Integer.MAX_VALUE | ==>my_<==in==>put<==                    ",
      "multiple matches across ranges | ==>my_o<==u==>tput<====>my_o<==u==>tput<== | out "
      + "   | in          | Integer.MAX_VALUE | ==>my_<==in==>put<====>my_<==in==>put<==",
      "match covering ranges          | ==>my_o<==u==>tp<==ut                      | "
      + "output | input       | Integer.MAX_VALUE | ==>my_<==input                         "
      + " ",
      "replacement with regex chars   | ==>my_input<==                             | _   "
      + "   | '/\\,.*+'   | Integer.MAX_VALUE | '==>my<==/\\,.*+==>input<=='            ",
      "replacement with symbols       | ==>my_input<==                             | _   "
      + "   | '!?^&#'     | Integer.MAX_VALUE | '==>my<==!?^&#==>input<=='              ",
      "replacement with brackets      | ==>my_input<==                             | _   "
      + "   | ')(][}{'    | Integer.MAX_VALUE | '==>my<==)(][}{==>input<=='             "
  })
  void replaceWithARegexAndReplacementNotTaintedAndMakeSureIastRequestContextIsCalled(
      String testString,
      String regex,
      String replacement,
      int numReplacements,
      String expected
  ) {
    // given
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    String self = addFromTaintFormat(taintedObjects, testString);
    String originalReplace = replace(self, regex, replacement, numReplacements);
    // when
    String result = module.onStringReplace(self, regex, replacement, numReplacements);
    TaintedObject taintedObject = taintedObjects.get(result);
    // then
    verify(tracer).activeSpan();
    // Matcher.replaceAll handles backslash escapes in the replacement, the module keeps them
    if (numReplacements > 0 && !replacement.contains("\\")) {
      assertEquals(originalReplace, result);
    }
    assertEquals(expected, taintFormat(result, taintedObject.getRanges()));
  }

  @TableTest({
      "scenario                       | testString                                 | "
      + "regex  | replacement     | numReplacements   | expected                           "
      + "                 ",
      "fully tainted                  | ==>masquita<==                             | as  "
      + "   | ==>os<==        | Integer.MAX_VALUE | ==>m<====>os<====>quita<==             "
      + "             ",
      "no match                       | ==>masquita<==                             | os  "
      + "   | ==>as<==        | Integer.MAX_VALUE | ==>masquita<==                         "
      + "             ",
      "untainted self                 | masquita                                   | as  "
      + "   | ==>os<==        | Integer.MAX_VALUE | m==>os<==quita                         "
      + "             ",
      "match outside ranges           | ==>m<==as==>qu<==i==>ta<==                 | as  "
      + "   | ==>os<==        | Integer.MAX_VALUE | ==>m<====>os<====>qu<==i==>ta<==       "
      + "             ",
      "longer replacement             | ==>my_input<==                             | in  "
      + "   | ==>out<==       | Integer.MAX_VALUE | ==>my_<====>out<====>put<==            "
      + "             ",
      "shorter replacement            | ==>my_output<==                            | out "
      + "   | ==>in<==        | Integer.MAX_VALUE | ==>my_<====>in<====>put<==             "
      + "             ",
      "single char replacement        | ==>my_input<==                             | _   "
      + "   | ==>-<==         | Integer.MAX_VALUE | ==>my<====>-<====>input<==             "
      + "             ",
      "match at range start           | ==>my<==_==>input<==                       | in  "
      + "   | ==>out<==       | Integer.MAX_VALUE | ==>my<==_==>out<====>put<==            "
      + "             ",
      "match at range end             | ==>my_in<==p==>ut<==                       | in  "
      + "   | ==>out<==       | Integer.MAX_VALUE | ==>my_<====>out<==p==>ut<==            "
      + "             ",
      "match between ranges           | ==>my_<==in==>put<==                       | in  "
      + "   | ==>out<==       | Integer.MAX_VALUE | ==>my_<====>out<====>put<==            "
      + "             ",
      "match across range end         | ==>my_i<==n==>put<==                       | in  "
      + "   | ==>out<==       | Integer.MAX_VALUE | ==>my_<====>out<====>put<==            "
      + "             ",
      "match across range start       | ==>my_<==i==>nput<==                       | in  "
      + "   | ==>out<==       | Integer.MAX_VALUE | ==>my_<====>out<====>put<==            "
      + "             ",
      "match across ranges            | ==>my_o<==u==>tput<==                      | out "
      + "   | ==>in<==        | Integer.MAX_VALUE | ==>my_<====>in<====>put<==             "
      + "             ",
      "multiple matches across ranges | ==>my_o<==u==>tput<====>my_o<==u==>tput<== | out "
      + "   | ==>in<==        | Integer.MAX_VALUE | ==>my_<====>in<====>put<====>my_"
      + "<====>in<====>put<==",
      "match covering ranges          | ==>my_o<==u==>tp<==ut                      | "
      + "output | ==>input<==     | Integer.MAX_VALUE | ==>my_<====>input<==               "
      + "                 ",
      "replace first only             | ==>my_o<==u==>tput<====>my_o<==u==>tput<== | out "
      + "   | ==>in<==        | 1                 | ==>my_<====>in<====>put<====>my_"
      + "o<==u==>tput<==     ",
      "no replacement                 | ==>my_o<==u==>tput<====>my_o<==u==>tput<== | out "
      + "   | ==>in<==        | 0                 | ==>my_o<==u==>tput<====>my_"
      + "o<==u==>tput<==          ",
      "replacement with regex chars   | ==>my_input<==                             | _   "
      + "   | '==>/\\,.*+<==' | Integer.MAX_VALUE | '==>my<====>/\\,.*+<====>input<=='     "
      + "             ",
      "replacement with symbols       | ==>my_input<==                             | _   "
      + "   | '==>!?^&#<=='   | Integer.MAX_VALUE | '==>my<====>!?^&#<====>input<=='       "
      + "             ",
      "replacement with brackets      | ==>my_input<==                             | _   "
      + "   | '==>)(][}{<=='  | Integer.MAX_VALUE | '==>my<====>)(][}{<====>input<=='      "
      + "             "
  })
  void replaceWithARegexAndReplacementTaintedAndMakeSureIastRequestContextIsCalled(
      String testString,
      String regex,
      String replacement,
      int numReplacements,
      String expected
  ) {
    // given
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    String self = addFromTaintFormat(taintedObjects, testString);
    String inputTainted = addFromTaintFormat(taintedObjects, replacement);
    String originalReplace = replace(self, regex, inputTainted, numReplacements);
    // when
    String result = module.onStringReplace(self, regex, inputTainted, numReplacements);
    TaintedObject taintedObject = taintedObjects.get(result);
    // then
    verify(tracer).activeSpan();
    // Matcher.replaceAll handles backslash escapes in the replacement, the module keeps them
    if (numReplacements > 0 && !replacement.contains("\\")) {
      assertEquals(originalReplace, result);
    }
    assertEquals(expected, taintFormat(result, taintedObject.getRanges()));
  }

  @TableTest({
    "scenario | type           | param          | expected      ",
    "string   | STRING         | ==>test<==     | ==>test<==    ",
    "builder  | STRING_BUILDER | ==>test<==     | ==>test<==    ",
    "buffer   | STRING_BUFFER  | ==>my_input<== | ==>my_input<=="
  })
  void valueOfAndMakeSureIastRequestContextIsCalled(
      CharSequenceType type,
      String param,
      String expected
  ) {
    // given
    CharSequence paramTainted = taintedCharSequence(type, param);
    String result = String.valueOf((Object) paramTainted);
    // when
    module.onStringValueOf(paramTainted, result);
    TaintedObject taintedObject = ctx.getTaintedObjects().get(result);
    // then
    verify(tracer).activeSpan();
    assertEquals(expected, taintFormat(result, taintedObject.getRanges()));
  }

  @Test
  void valueOfWithTaintableObjectAndMakeSureIastRequestContextIsCalled() {
    // given
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    Taintable param = new MockTaintable();
    taintObject(taintedObjects, param, taintedSource());
    String result = String.valueOf(param);
    // when
    module.onStringValueOf(param, result);
    TaintedObject taintedObject = taintedObjects.get(result);
    // then
    verify(tracer).activeSpan();
    assertEquals("==>my_input<==", taintFormat(result, taintedObject.getRanges()));
  }

  /**
   * {@code \\t} and {@code \\n} in the strings stand for the actual characters.
   */
  @EnabledForJreRange(min = JRE.JAVA_15)
  @TableTest({
    "scenario  | testString             | expected              ",
    "tab       | '==>hello world\\t<==' | '==>hello world\\t<=='",
    "new line  | '==>hello world\\n<==' | '==>hello world\\n<=='",
    "no escape | '==>hello worldn<=='   | '==>hello worldn<=='  "
  })
  void translateEscapes(String testString, String expected) throws ReflectiveOperationException {
    // given
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    String self = addFromTaintFormat(taintedObjects, unescape(testString));
    // String.translateEscapes() is only available from Java 15
    String result = (String) String.class.getMethod("translateEscapes").invoke(self);
    // when
    module.onStringTranslateEscapes(self, result);
    TaintedObject taintedObject = taintedObjects.get(result);
    // then
    assertEquals(unescape(expected), taintFormat(result, taintedObject.getRanges()));
  }

  @Test
  void valueOfWithSpecialObjectsAndMakeSureIastRequestContextIsCalled() {
    // given
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    Object param = new Object() {
      @Override
      public String toString() {
        return "my_input";
      }
    };
    taintObject(taintedObjects, param, taintedSource());
    String result = String.valueOf(param);
    // when
    module.onStringValueOf(param, result);
    TaintedObject taintedObject = taintedObjects.get(result);
    // then
    verify(tracer).activeSpan();
    assertEquals("==>my_input<==", taintFormat(result, taintedObject.getRanges()));
  }

  @TableTest({
    "scenario              | type           | self | length | mockCalls",
    "builder, other length | STRING_BUILDER | 123  | 2      | 0        ",
    "empty builder         | STRING_BUILDER | ''   | 0      | 1        ",
    "buffer, other length  | STRING_BUFFER  | 123  | 2      | 0        ",
    "empty buffer          | STRING_BUFFER  | ''   | 0      | 1        "
  })
  void onStringBuilderSetLengthIsEmptyOrDifferentLengths(
      CharSequenceType type,
      String self,
      int length,
      int mockCalls
  ) {
    // given
    doReturn(null).when(tracer).activeSpan();
    CharSequence builder = type.create(self);
    setLength(builder, builder.length());
    // when
    module.onStringBuilderSetLength(builder, length);
    // then
    verifyActiveSpanCalls(mockCalls);
  }

  @TableTest({
      "scenario            | type           | input                   | length | "
      + "expected            ",
      "builder, fully      | STRING_BUILDER | ==>0123<==              | 3      | "
      + "==>012<==           ",
      "builder, middle     | STRING_BUILDER | 0123==>456<==78         | 5      | "
      + "0123==>4<==         ",
      "builder, two ranges | STRING_BUILDER | 01==>234<==5==>678<==90 | 8      | "
      + "01==>234<==5==>67<==",
      "buffer, fully       | STRING_BUFFER  | ==>0123<==              | 3      | "
      + "==>012<==           ",
      "buffer, middle      | STRING_BUFFER  | 0123==>456<==78         | 5      | "
      + "0123==>4<==         ",
      "buffer, two ranges  | STRING_BUFFER  | 01==>234<==5==>678<==90 | 8      | "
      + "01==>234<==5==>67<=="
  })
  void onStringBuilderSetLength(CharSequenceType type, String input, int length, String expected) {
    // given
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    CharSequence self = taintedCharSequence(type, input);
    setLength(self, length);
    String result = self.toString();
    // when
    module.onStringBuilderSetLength(self, length);
    TaintedObject taintedObject = taintedObjects.get(self);
    // then
    verify(tracer).activeSpan();
    assertEquals(expected, taintFormat(result, taintedObject.getRanges()));
  }

  @TableTest({
    "scenario               | type           | input           | length",
    "builder, emptied       | STRING_BUILDER | ==>0123<==      | 0     ",
    "builder, range cut off | STRING_BUILDER | 0123==>456<==78 | 3     ",
    "buffer, emptied        | STRING_BUFFER  | ==>0123<==      | 0     ",
    "buffer, range cut off  | STRING_BUFFER  | 0123==>456<==78 | 3     "
  })
  void onStringBuilderSetLengthUntaintingAfterSetLength(
      CharSequenceType type,
      String input,
      int length
  ) {
    // given
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    CharSequence self = taintedCharSequence(type, input);
    setLength(self, length);
    // when
    module.onStringBuilderSetLength(self, length);
    TaintedObject taintedObject = taintedObjects.get(self);
    // then
    verify(tracer).activeSpan();
    assertNull(taintedObject);
  }

  /**
   * Keeps {@code value} strongly reachable for the duration of the test.
   */
  private <T> T hold(T value) {
    objectHolder.add(value);
    return value;
  }

  private StringBuilder taintedBuilder(String value) {
    return (StringBuilder) hold(taintedCharSequence(CharSequenceType.STRING_BUILDER, value));
  }

  /**
   * Builds a char sequence of the given type, tainted with the marked ranges of {@code value}.
   */
  private CharSequence taintedCharSequence(CharSequenceType type, String value) {
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    if (type == STRING) {
      return addFromTaintFormat(taintedObjects, value);
    }
    return (CharSequence) addFromTaintFormat(taintedObjects, (Appendable) type.create(value));
  }

  private void verifyNoMoreMockInteractions() {
    verifyNoMoreInteractions(tracer, span, reqCtx, traceSegment, reporter, overheadController);
  }

  private void verifyActiveSpanCalls(int times) {
    verify(tracer, times(times)).activeSpan();
    verifyNoMoreMockInteractions();
  }

  /**
   * Verifies the request context lookups done to fetch the tainted objects, and nothing else.
   */
  private void verifyContextLookups(int times) {
    verify(tracer, times(times)).activeSpan();
    verify(span, times(times)).getRequestContext();
    verify(reqCtx, times(times)).getData(RequestContextSlot.IAST);
    verifyNoMoreMockInteractions();
  }

  /**
   * Checks that {@code target} is tainted as described by {@code expected}, or not tainted.
   */
  private void assertTainted(Object target, String expected) {
    TaintedObject tainted = ctx.getTaintedObjects().get(target);
    if (fromTaintFormat(expected) != null) {
      assertNotNull(tainted);
      String value = tainted.get().toString();
      assertEquals(getStringFromTaintFormat(expected), value);
      assertEquals(expected, taintFormat(value, tainted.getRanges()));
    } else {
      assertNull(tainted);
    }
  }

  /**
   * Checks the taint format of {@code value}, tainted or not.
   */
  private void assertTaintFormat(String value, String expectedTainted) {
    TaintedObject tainted = ctx.getTaintedObjects().get(value);
    Range[] ranges = tainted == null ? null : tainted.getRanges();
    assertEquals(expectedTainted, taintFormat(value, ranges), () -> Arrays.toString(ranges));
  }

  private static void assertCaseChange(
      String self,
      String result,
      TaintedObject taintedObject,
      String expected,
      int lengthSelf,
      int lengthResult,
      List<List<Integer>> expectedRanges
  ) {
    assertEquals(lengthSelf, self.length());
    assertEquals(lengthResult, result.length());
    Range[] ranges = taintedObject.getRanges();
    assertEquals(expected, taintFormat(result, ranges));
    assertEquals(expectedRanges.size(), ranges.length);
    for (int index = 0; index < ranges.length; index++) {
      List<Integer> expectedRange = expectedRanges.get(index);
      assertEquals((int) expectedRange.get(0), ranges[index].getStart());
      assertEquals((int) expectedRange.get(1), ranges[index].getLength());
    }
  }

  /**
   * Mimics {@code String.repeat}, which returns the instance itself when nothing changes, as the
   * shared literals of the Groovy test did.
   */
  private static String repeatResult(String self, String expected) {
    return expected.equals(self) ? self : expected;
  }

  /**
   * Converts the {@link #NULL_ELEMENT} items of a list cell to {@code null} elements.
   */
  private static String[] withNulls(List<String> values) {
    if (values == null) {
      return null;
    }
    String[] result = new String[values.size()];
    for (int index = 0; index < result.length; index++) {
      String value = values.get(index);
      result[index] = NULL_ELEMENT.equals(value) ? null : value;
    }
    return result;
  }

  private static String concat(String[] args) {
    StringBuilder result = new StringBuilder();
    if (args != null) {
      for (String arg : args) {
        result.append(arg);
      }
    }
    return result.toString();
  }

  private static String replace(String self, String regex, String replacement, int numReplacements) {
    return numReplacements > 1
        ? self.replaceAll(regex, replacement)
        : self.replaceFirst(regex, replacement);
  }

  private static void setLength(CharSequence self, int length) {
    if (self instanceof StringBuilder) {
      ((StringBuilder) self).setLength(length);
    } else if (self instanceof StringBuffer) {
      ((StringBuffer) self).setLength(length);
    }
  }

  /**
   * Replaces the {@code \\r}, {@code \\n} and {@code \\t} escapes of a table cell.
   */
  private static String unescape(String value) {
    return value.replace("\\r", "\r").replace("\\n", "\n").replace("\\t", "\t");
  }

  /**
   * Builds a format argument from its table notation, see {@link #onStringFormat}.
   */
  private static Object formatArgument(String value) throws ParseException {
    if (value.startsWith("double(")) {
      return Double.valueOf(innerValue(value));
    }
    if (value.startsWith("date(")) {
      return date("yyyy.MM.dd", innerValue(value));
    }
    if (value.startsWith("time(")) {
      return date("HH:mm ss", innerValue(value));
    }
    return value;
  }

  private static String innerValue(String value) {
    return value.substring(value.indexOf('(') + 1, value.length() - 1);
  }

  private static Date date(String pattern, String value) throws ParseException {
    return new SimpleDateFormat(pattern).parse(value);
  }

  private static Source taintedSource() {
    return new Source(SourceTypes.REQUEST_PARAMETER_VALUE, "name", "value");
  }

  /**
   * Kind of char sequence built from a table value.
   */
  enum CharSequenceType {
    STRING,
    STRING_BUILDER,
    STRING_BUFFER;
    CharSequence create(String value) {
      switch (this) {
        case STRING:
          return value;
        case STRING_BUILDER:
          return new StringBuilder(value);
        default:
          return new StringBuffer(value);
      }
    }
  }

  private static class MockTaintable implements Taintable {
    private Taintable.Source source;

    @Override
    public Taintable.Source $$DD$getSource() {
      return source;
    }

    @Override
    public void $$DD$setSource(Taintable.Source source) {
      this.source = source;
    }

    @Override
    public String toString() {
      return "my_input";
    }
  }
}
