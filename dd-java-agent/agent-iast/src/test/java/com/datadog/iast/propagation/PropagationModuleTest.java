package com.datadog.iast.propagation;

import static com.datadog.iast.propagation.PropagationModuleTest.TargetType.STRING;
import static com.datadog.iast.taint.Ranges.highestPriorityRange;
import static datadog.trace.api.iast.SourceTypes.GRPC_BODY;
import static datadog.trace.api.iast.SourceTypes.KAFKA_MESSAGE_KEY;
import static datadog.trace.api.iast.SourceTypes.REQUEST_PARAMETER_NAME;
import static datadog.trace.api.iast.SourceTypes.REQUEST_PARAMETER_VALUE;
import static datadog.trace.api.iast.VulnerabilityMarks.LDAP_INJECTION_MARK;
import static datadog.trace.api.iast.VulnerabilityMarks.NOT_MARKED;
import static datadog.trace.api.iast.VulnerabilityMarks.UNVALIDATED_REDIRECT_MARK;
import static java.util.stream.Collectors.joining;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import com.datadog.iast.IastModuleImplJavaTestBase;
import com.datadog.iast.model.Range;
import com.datadog.iast.model.Source;
import com.datadog.iast.taint.Ranges;
import com.datadog.iast.taint.TaintUtils;
import com.datadog.iast.taint.TaintedObject;
import com.datadog.iast.taint.TaintedObjects;
import datadog.trace.api.Config;
import datadog.trace.api.iast.IastContext;
import datadog.trace.api.iast.Taintable;
import datadog.trace.api.iast.propagation.PropagationModule;
import java.lang.ref.Reference;
import java.lang.reflect.Field;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.tabletest.junit.TableTest;

class PropagationModuleTest extends IastModuleImplJavaTestBase {
  private static final int MAX_VALUE_LENGTH = Config.get().getIastTruncationMaxValueLength();
  private PropagationModule module;

  @BeforeEach
  void setup() {
    module = new PropagationModuleImpl();
  }

  @ParameterizedTest(name = "{0} not taintable")
  @MethodSource("notTaintableArguments")
  void notTaintable(String description, Consumer<PropagationModule> call, ContextCall contextCall) {
    // when: there is no context by default
    call.accept(module);
    // then: no mock calls should happen
    verifyNoMockInteractions();
    // when: there is a context
    contextCall.call(module, ctx);
    // then: no mock calls should happen
    verifyNoMockInteractions();
  }

  static Stream<Arguments> notTaintableArguments() {
    return Stream.of(
        notTaintableCase("taintObject(null, origin)", module -> module.taintObject(
            null,
            REQUEST_PARAMETER_VALUE
        ), (module, context) -> module.taintObject(context, null, REQUEST_PARAMETER_VALUE)),
        notTaintableCase("taintString(null, origin)", module -> module.taintString(
            null,
            REQUEST_PARAMETER_VALUE
        ), (module, context) -> module.taintString(context, null, REQUEST_PARAMETER_VALUE)),
        notTaintableCase("taintObject(null, origin, name)", module -> module.taintObject(
            null,
            REQUEST_PARAMETER_VALUE,
            "name"
        ), (module, context) -> module.taintObject(context, null, REQUEST_PARAMETER_VALUE, "name")),
        notTaintableCase("taintString(null, origin, name)", module -> module.taintString(
            null,
            REQUEST_PARAMETER_VALUE,
            "name"
        ), (module, context) -> module.taintString(context, null, REQUEST_PARAMETER_VALUE, "name")),
        notTaintableCase("taintObject(null, origin, name, value)", module -> module.taintObject(
            null,
            REQUEST_PARAMETER_VALUE,
            "name",
            "value"
        ), (module, context) -> module.taintObject(
            context,
            null,
            REQUEST_PARAMETER_VALUE,
            "name",
            "value")),
        notTaintableCase("taintString(null, origin, name, value)", module -> module.taintString(
            null,
            REQUEST_PARAMETER_VALUE,
            "name",
            "value"
        ), (module, context) -> module.taintString(
            context,
            null,
            REQUEST_PARAMETER_VALUE,
            "name",
            "value")),
        notTaintableCase("taintObjectRange(null, origin, start, length)", module -> module.taintObjectRange(
            null,
            REQUEST_PARAMETER_VALUE,
            0,
            10
        ), (module, context) -> module.taintObjectRange(
            context,
            null,
            REQUEST_PARAMETER_VALUE,
            0,
            10)),
        notTaintableCase("taintStringRange(null, origin, start, length)", module -> module.taintStringRange(
            null,
            REQUEST_PARAMETER_VALUE,
            0,
            10
        ), (module, context) -> module.taintStringRange(
            context,
            null,
            REQUEST_PARAMETER_VALUE,
            0,
            10)),
        notTaintableCase("taintObjectIfTainted(null, input)", module -> module.taintObjectIfTainted(
            null,
            "test"
        ), (module, context) -> module.taintObjectIfTainted(context, null, "test")),
        notTaintableCase("taintStringIfTainted(null, input)", module -> module.taintStringIfTainted(
            null,
            "test"
        ), (module, context) -> module.taintStringIfTainted(context, null, "test")),
        notTaintableCase("taintObjectIfTainted(target, null)", module -> module.taintObjectIfTainted(
            date(),
            null
        ), (module, context) -> module.taintObjectIfTainted(context, date(), null)),
        notTaintableCase("taintStringIfTainted(target, null)", module -> module.taintStringIfTainted(
            "test",
            null
        ), (module, context) -> module.taintStringIfTainted(context, "test", null)),
        notTaintableCase("taintObjectIfTainted(null, input, keepRanges, mark)", module -> module.taintObjectIfTainted(
            null,
            "test",
            false,
            NOT_MARKED
        ), (module, context) -> module.taintObjectIfTainted(
            context,
            null,
            "test",
            false,
            NOT_MARKED)),
        notTaintableCase("taintStringIfTainted(null, input, keepRanges, mark)", module -> module.taintStringIfTainted(
            null,
            "test",
            false,
            NOT_MARKED
        ), (module, context) -> module.taintStringIfTainted(
            context,
            null,
            "test",
            false,
            NOT_MARKED)),
        notTaintableCase("taintObjectIfTainted(target, null, keepRanges, mark)", module -> module.taintObjectIfTainted(
            date(),
            null,
            false,
            NOT_MARKED
        ), (module, context) -> module.taintObjectIfTainted(
            context,
            date(),
            null,
            false,
            NOT_MARKED
        )),
        notTaintableCase("taintStringIfTainted(target, null, keepRanges, mark)", module -> module.taintStringIfTainted(
            "test",
            null,
            false,
            NOT_MARKED
        ), (module, context) -> module.taintStringIfTainted(
            context,
            "test",
            null,
            false,
            NOT_MARKED)),
        notTaintableCase("taintObjectIfRangeTainted(null, input, start, length, keepRanges, mark)", module -> module.taintObjectIfRangeTainted(
            null,
            "test",
            0,
            4,
            false,
            NOT_MARKED
        ), (module, context) -> module.taintObjectIfRangeTainted(
            context,
            null,
            "test",
            0,
            4,
            false,
            NOT_MARKED)),
        notTaintableCase("taintStringIfRangeTainted(null, input, start, length, keepRanges, mark)", module -> module.taintStringIfRangeTainted(
            null,
            "test",
            0,
            4,
            false,
            NOT_MARKED
        ), (module, context) -> module.taintStringIfRangeTainted(
            context,
            null,
            "test",
            0,
            4,
            false,
            NOT_MARKED)),
        notTaintableCase("taintObjectIfRangeTainted(target, null, start, length, keepRanges, mark)", module -> module.taintObjectIfRangeTainted(
            date(),
            null,
            0,
            4,
            false,
            NOT_MARKED
        ), (module, context) -> module.taintObjectIfRangeTainted(
            context,
            date(),
            null,
            0,
            4,
            false,
            NOT_MARKED
        )),
        notTaintableCase("taintStringIfRangeTainted(target, null, start, length, keepRanges, mark)", module -> module.taintStringIfRangeTainted(
            "test",
            null,
            0,
            4,
            false,
            NOT_MARKED
        ), (module, context) -> module.taintStringIfRangeTainted(
            context,
            "test",
            null,
            0,
            4,
            false,
            NOT_MARKED)),
        notTaintableCase("taintObjectIfTainted(null, input, origin)", module -> module.taintObjectIfTainted(
            null,
            "test",
            REQUEST_PARAMETER_VALUE
        ), (module, context) -> module.taintObjectIfTainted(
            context,
            null,
            "test",
            REQUEST_PARAMETER_VALUE)),
        notTaintableCase("taintStringIfTainted(null, input, origin)", module -> module.taintStringIfTainted(
            null,
            "test",
            REQUEST_PARAMETER_VALUE
        ), (module, context) -> module.taintStringIfTainted(
            context,
            null,
            "test",
            REQUEST_PARAMETER_VALUE)),
        notTaintableCase("taintObjectIfTainted(target, null, origin)", module -> module.taintObjectIfTainted(
            date(),
            null,
            REQUEST_PARAMETER_VALUE
        ), (module, context) -> module.taintObjectIfTainted(
            context,
            date(),
            null,
            REQUEST_PARAMETER_VALUE
        )),
        notTaintableCase("taintStringIfTainted(target, null, origin)", module -> module.taintStringIfTainted(
            "test",
            null,
            REQUEST_PARAMETER_VALUE
        ), (module, context) -> module.taintStringIfTainted(
            context,
            "test",
            null,
            REQUEST_PARAMETER_VALUE)),
        notTaintableCase("taintObjectIfTainted(null, input, origin, name)", module -> module.taintObjectIfTainted(
            null,
            "test",
            REQUEST_PARAMETER_VALUE,
            "name"
        ), (module, context) -> module.taintObjectIfTainted(
            context,
            null,
            "test",
            REQUEST_PARAMETER_VALUE,
            "name")),
        notTaintableCase("taintStringIfTainted(null, input, origin, name)", module -> module.taintStringIfTainted(
            null,
            "test",
            REQUEST_PARAMETER_VALUE,
            "name"
        ), (module, context) -> module.taintStringIfTainted(
            context,
            null,
            "test",
            REQUEST_PARAMETER_VALUE,
            "name")),
        notTaintableCase("taintObjectIfTainted(target, null, origin, name)", module -> module.taintObjectIfTainted(
            date(),
            null,
            REQUEST_PARAMETER_VALUE,
            "name"
        ), (module, context) -> module.taintObjectIfTainted(
            context,
            date(),
            null,
            REQUEST_PARAMETER_VALUE,
            "name"
        )),
        notTaintableCase("taintStringIfTainted(target, null, origin, name)", module -> module.taintStringIfTainted(
            "test",
            null,
            REQUEST_PARAMETER_VALUE,
            "name"
        ), (module, context) -> module.taintStringIfTainted(
            context,
            "test",
            null,
            REQUEST_PARAMETER_VALUE,
            "name")),
        notTaintableCase("taintObjectIfTainted(null, input, origin, name, value)", module -> module.taintObjectIfTainted(
            null,
            "test",
            REQUEST_PARAMETER_VALUE,
            "name",
            "value"
        ), (module, context) -> module.taintObjectIfTainted(
            context,
            null,
            "test",
            REQUEST_PARAMETER_VALUE,
            "name",
            "value")),
        notTaintableCase("taintStringIfTainted(null, input, origin, name, value)", module -> module.taintStringIfTainted(
            null,
            "test",
            REQUEST_PARAMETER_VALUE,
            "name",
            "value"
        ), (module, context) -> module.taintStringIfTainted(
            context,
            null,
            "test",
            REQUEST_PARAMETER_VALUE,
            "name",
            "value")),
        notTaintableCase("taintObjectIfTainted(target, null, origin, name, value)", module -> module.taintObjectIfTainted(
            date(),
            null,
            REQUEST_PARAMETER_VALUE,
            "name",
            "value"
        ), (module, context) -> module.taintObjectIfTainted(
            context,
            date(),
            null,
            REQUEST_PARAMETER_VALUE,
            "name",
            "value"
        )),
        notTaintableCase("taintStringIfTainted(target, null, origin, name, value)", module -> module.taintStringIfTainted(
            "test",
            null,
            REQUEST_PARAMETER_VALUE,
            "name",
            "value"
        ), (module, context) -> module.taintStringIfTainted(
            context,
            "test",
            null,
            REQUEST_PARAMETER_VALUE,
            "name",
            "value")),
        notTaintableCase("taintObjectIfAnyTainted(null, inputs)", module -> module.taintObjectIfAnyTainted(
            null,
            new Object[] {"test"}
        ), (module, context) -> module.taintObjectIfAnyTainted(
            context,
            null,
            new Object[] {"test"})),
        notTaintableCase("taintStringIfAnyTainted(null, inputs)", module -> module.taintStringIfAnyTainted(
            null,
            new Object[] {"test"}
        ), (module, context) -> module.taintStringIfAnyTainted(
            context,
            null,
            new Object[] {"test"})),
        notTaintableCase("taintObjectIfAnyTainted(target, null)", module -> module.taintObjectIfAnyTainted(
            date(),
            null
        ), (module, context) -> module.taintObjectIfAnyTainted(context, date(), null)),
        notTaintableCase("taintStringIfAnyTainted(target, null)", module -> module.taintStringIfAnyTainted(
            "test",
            null
        ), (module, context) -> module.taintStringIfAnyTainted(context, "test", null)),
        notTaintableCase("taintObjectIfAnyTainted(target, empty inputs)", module -> module.taintObjectIfAnyTainted(
            date(),
            new Object[0]
        ), (module, context) -> module.taintObjectIfAnyTainted(context, date(), new Object[0])),
        notTaintableCase("taintStringIfAnyTainted(target, empty inputs)", module -> module.taintStringIfAnyTainted(
            "test",
            new Object[0]
        ), (module, context) -> module.taintStringIfAnyTainted(context, "test", new Object[0])),
        notTaintableCase("taintObjectDeeply(null, origin, filter)", module -> module.taintObjectDeeply(null, REQUEST_PARAMETER_VALUE, clazz -> true), (
                                                                                                                                                          module,
                                                                                                                                                          context
                                                                                                                                                      ) -> module.taintObjectDeeply(context, null, REQUEST_PARAMETER_VALUE, clazz -> true)),
        notTaintableCase("findSource(null)", module -> module.findSource(null), (module, context) -> module.findSource(
            context,
            null
        )),
        notTaintableCase("isTainted(null)", module -> module.isTainted(null), (module, context) -> module.isTainted(
            context,
            null
        ))
    );
  }

  @ParameterizedTest(name = "{0} without span")
  @MethodSource("withoutSpanArguments")
  void withoutSpan(String description, Consumer<PropagationModule> call) {
    doReturn(null).when(tracer).activeSpan();
    // when
    call.accept(module);
    // then
    verify(tracer).activeSpan();
    verifyNoMoreInteractions(tracer);
    verifyNoInteractions(span, reqCtx, traceSegment, reporter, overheadController);
  }

  static Stream<Arguments> withoutSpanArguments() {
    return Stream.of(
        withoutSpanCase("taintObject(target, origin)", module -> module.taintObject(
            date(),
            REQUEST_PARAMETER_VALUE
        )),
        withoutSpanCase("taintString(target, origin)", module -> module.taintString(
            "test",
            REQUEST_PARAMETER_VALUE
        )),
        withoutSpanCase("taintObject(target, origin, name)", module -> module.taintObject(
            date(),
            REQUEST_PARAMETER_VALUE,
            "name"
        )),
        withoutSpanCase("taintString(target, origin, name)", module -> module.taintString(
            "test",
            REQUEST_PARAMETER_VALUE,
            "name"
        )),
        withoutSpanCase("taintObject(target, origin, name, value)", module -> module.taintObject(
            date(),
            REQUEST_PARAMETER_VALUE,
            "name",
            "value"
        )),
        withoutSpanCase("taintString(target, origin, name, value)", module -> module.taintString(
            "test",
            REQUEST_PARAMETER_VALUE,
            "name",
            "value"
        )),
        withoutSpanCase("taintObjectRange(target, origin, start, length)", module -> module.taintObjectRange(
            date(),
            REQUEST_PARAMETER_VALUE,
            0,
            10
        )),
        withoutSpanCase("taintStringRange(target, origin, start, length)", module -> module.taintStringRange(
            "test",
            REQUEST_PARAMETER_VALUE,
            0,
            10
        )),
        withoutSpanCase("taintObjectIfTainted(target, input)", module -> module.taintObjectIfTainted(
            date(),
            "test"
        )),
        withoutSpanCase("taintStringIfTainted(target, input)", module -> module.taintStringIfTainted(
            "test",
            "test"
        )),
        withoutSpanCase("taintObjectIfRangeTainted(target, input, start, length, keepRanges, mark)", module -> module.taintObjectIfRangeTainted(
            date(),
            "test",
            0,
            4,
            false,
            NOT_MARKED
        )),
        withoutSpanCase("taintStringIfRangeTainted(target, input, start, length, keepRanges, mark)", module -> module.taintStringIfRangeTainted(
            "test",
            "test",
            0,
            4,
            false,
            NOT_MARKED
        )),
        withoutSpanCase("taintObjectIfTainted(target, input, keepRanges, mark)", module -> module.taintObjectIfTainted(
            date(),
            "test",
            false,
            NOT_MARKED
        )),
        withoutSpanCase("taintStringIfTainted(target, input, keepRanges, mark)", module -> module.taintStringIfTainted(
            "test",
            "test",
            false,
            NOT_MARKED
        )),
        withoutSpanCase("taintObjectIfTainted(target, input, origin)", module -> module.taintObjectIfTainted(
            date(),
            "test",
            REQUEST_PARAMETER_VALUE
        )),
        withoutSpanCase("taintStringIfTainted(target, input, origin)", module -> module.taintStringIfTainted(
            "test",
            "test",
            REQUEST_PARAMETER_VALUE
        )),
        withoutSpanCase("taintObjectIfTainted(target, input, origin, name)", module -> module.taintObjectIfTainted(
            date(),
            "test",
            REQUEST_PARAMETER_VALUE,
            "name"
        )),
        withoutSpanCase("taintStringIfTainted(target, input, origin, name)", module -> module.taintStringIfTainted(
            "test",
            "test",
            REQUEST_PARAMETER_VALUE,
            "name"
        )),
        withoutSpanCase("taintObjectIfTainted(target, input, origin, name, value)", module -> module.taintObjectIfTainted(
            date(),
            "test",
            REQUEST_PARAMETER_VALUE,
            "name",
            "value"
        )),
        withoutSpanCase("taintStringIfTainted(target, input, origin, name, value)", module -> module.taintStringIfTainted(
            "test",
            "test",
            REQUEST_PARAMETER_VALUE,
            "name",
            "value"
        )),
        withoutSpanCase("taintObjectIfAnyTainted(target, inputs)", module -> module.taintObjectIfAnyTainted(
            date(),
            new Object[] {"test"}
        )),
        withoutSpanCase("taintStringIfAnyTainted(target, inputs)", module -> module.taintStringIfAnyTainted(
            "test",
            new Object[] {"test"}
        )),
        withoutSpanCase("taintObjectDeeply(target, origin, filter)", module -> module.taintObjectDeeply(
        "t"
        + "est", REQUEST_PARAMETER_VALUE, clazz -> true)),
        withoutSpanCase("findSource(target)", module -> module.findSource("test")),
        withoutSpanCase("isTainted(target)", module -> module.isTainted("test"))
    );
  }

  @TableTest({
    "scenario       | target        ",
    "string         | STRING        ",
    "string builder | STRING_BUILDER",
    "date           | DATE          ",
    "taintable      | TAINTABLE     "
  })
  void taint(TargetType target) {
    // given
    Object toTaint = target.create();
    String value = toTaint instanceof CharSequence ? toTaint.toString() : null;
    Source source = taintedSource(value);
    Range[] ranges = Ranges.forObject(source);
    // when
    if (toTaint instanceof String) {
      module.taintString((String) toTaint, source.getOrigin(), source.getName(), source.getValue());
    } else {
      module.taintObject(toTaint, source.getOrigin(), source.getName(), source.getValue());
    }
    // then
    assertTainted(getTaintedObject(toTaint), ranges);
  }

  @TableTest({
    "scenario       | target         | start | length",
    "string         | STRING         | 0     | 2     ",
    "string builder | STRING_BUILDER | 0     | 2     ",
    "date           | DATE           | 0     | 2     ",
    "taintable      | TAINTABLE      | 0     | 2     "
  })
  void taintWithRange(TargetType target, int start, int length) {
    // given
    Object toTaint = target.create();
    String value = toTaint instanceof CharSequence ? toTaint.toString() : null;
    Source source = new Source(REQUEST_PARAMETER_VALUE, null, value);
    Range[] ranges = {new Range(start, length, source, NOT_MARKED)};
    // when
    if (toTaint instanceof String) {
      module.taintStringRange((String) toTaint, source.getOrigin(), start, length);
    } else {
      module.taintObjectRange(toTaint, source.getOrigin(), start, length);
    }
    // then
    assertTainted(getTaintedObject(toTaint), ranges);
  }

  @TableTest({
      "scenario                          | target                                    | "
      + "input                                    ",
      "all target and input combinations | {STRING, STRING_BUILDER, DATE, TAINTABLE} | "
      + "{STRING, STRING_BUILDER, DATE, TAINTABLE}"
  })
  void taintIfTaintedKeepingRanges(TargetType targetType, TargetType inputType) {
    // given
    Object target = targetType.create();
    Object input = inputType.create();
    Range[] ranges = twoRanges(taintedSource());
    // when: input is not tainted
    taintIfTainted(target, input, true, NOT_MARKED);
    // then
    assertNull(getTaintedObject(target));
    // when: input is tainted
    TaintedObject taintedFrom = taintObject(input, ranges);
    taintIfTainted(target, input, true, NOT_MARKED);
    // then
    TaintedObject tainted = getTaintedObject(target);
    if (target instanceof Taintable) {
      // only first range is kept
      assertTainted(tainted, new Range[] {taintedFrom.getRanges()[0]});
    } else {
      assertTainted(tainted, taintedFrom.getRanges());
    }
  }

  @TableTest({
      "scenario                          | target                                    | "
      + "input                                    ",
      "all target and input combinations | {STRING, STRING_BUILDER, DATE, TAINTABLE} | "
      + "{STRING, STRING_BUILDER, DATE, TAINTABLE}"
  })
  void taintIfTaintedWithRanges(TargetType targetType, TargetType inputType) {
    // given
    Object target = targetType.create();
    Object input = inputType.create();
    Range[] ranges = {new Range(0, 2, taintedSource(), NOT_MARKED)};
    // when: input is not tainted
    taintIfRangeTainted(target, input, 0, 2);
    // then
    assertNull(getTaintedObject(target));
    // when: input tainted but range does not overlap
    TaintedObject firstTaintedFrom = taintObject(input, ranges);
    taintIfRangeTainted(target, input, 4, 3);
    // then
    TaintedObject firstTainted = getTaintedObject(target);
    if (input instanceof Taintable) {
      // Taintable has no ranges so it will always overlap
      assertTainted(firstTainted, new Range[] {firstTaintedFrom.getRanges()[0]});
    } else {
      assertNull(firstTainted);
    }
    // when: input is tainted and range overlaps
    ctx.getTaintedObjects().clear();
    TaintedObject secondTaintedFrom = taintObject(input, ranges);
    taintIfRangeTainted(target, input, 0, 2);
    // then
    TaintedObject secondTainted = getTaintedObject(target);
    if (target instanceof Taintable) {
      // only first range is kept
      assertTainted(secondTainted, new Range[] {secondTaintedFrom.getRanges()[0]});
    } else {
      assertTainted(secondTainted, secondTaintedFrom.getRanges());
    }
  }

  @TableTest({
      "scenario                          | target                                    | "
      + "input                                    ",
      "all target and input combinations | {STRING, STRING_BUILDER, DATE, TAINTABLE} | "
      + "{STRING, STRING_BUILDER, DATE, TAINTABLE}"
  })
  void taintIfTaintedKeepingRangesWithAMark(TargetType targetType, TargetType inputType) {
    // given
    Object target = targetType.create();
    Object input = inputType.create();
    // taintable does not support multiple ranges or marks
    assumeFalse(target instanceof Taintable);
    Range[] ranges = twoRanges(taintedSource());
    int mark = UNVALIDATED_REDIRECT_MARK;
    // when: input is not tainted
    taintIfTainted(target, input, true, mark);
    // then
    assertNull(getTaintedObject(target));
    // when: input is tainted
    TaintedObject taintedFrom = taintObject(input, ranges);
    taintIfTainted(target, input, true, mark);
    // then
    assertTainted(getTaintedObject(target), taintedFrom.getRanges(), mark);
  }

  @TableTest({
      "scenario                          | target                                    | "
      + "input                                    ",
      "all target and input combinations | {STRING, STRING_BUILDER, DATE, TAINTABLE} | "
      + "{STRING, STRING_BUILDER, DATE, TAINTABLE}"
  })
  void taintIfTaintedNotKeepingRanges(TargetType targetType, TargetType inputType) {
    // given
    Object target = targetType.create();
    Object input = inputType.create();
    Range[] ranges = twoRanges(taintedSource());
    // when: input is not tainted
    taintIfTainted(target, input, false, NOT_MARKED);
    // then
    assertNull(getTaintedObject(target));
    // when: input is tainted
    TaintedObject taintedFrom = taintObject(input, ranges);
    taintIfTainted(target, input, false, NOT_MARKED);
    // then
    assertTainted(
        getTaintedObject(target),
        new Range[] {highestPriorityRange(taintedFrom.getRanges())}
    );
  }

  @TableTest({
      "scenario                          | target                                    | "
      + "input                                    ",
      "all target and input combinations | {STRING, STRING_BUILDER, DATE, TAINTABLE} | "
      + "{STRING, STRING_BUILDER, DATE, TAINTABLE}"
  })
  void taintIfTaintedNotKeepingRangesWithAMark(TargetType targetType, TargetType inputType) {
    // given
    Object target = targetType.create();
    Object input = inputType.create();
    // taintable does not support marks
    assumeFalse(target instanceof Taintable);
    Range[] ranges = twoRanges(taintedSource());
    int mark = LDAP_INJECTION_MARK;
    // when: input is not tainted
    taintIfTainted(target, input, false, mark);
    // then
    assertNull(getTaintedObject(target));
    // when: input is tainted
    TaintedObject taintedFrom = taintObject(input, ranges);
    taintIfTainted(target, input, false, mark);
    // then
    assertTainted(
        getTaintedObject(target),
        new Range[] {highestPriorityRange(taintedFrom.getRanges())},
        mark
    );
  }

  @TableTest({
      "scenario                          | target                                    | "
      + "input                                    ",
      "all target and input combinations | {STRING, STRING_BUILDER, DATE, TAINTABLE} | "
      + "{STRING, STRING_BUILDER, DATE, TAINTABLE}"
  })
  void taintIfAnyTaintedKeepingRanges(TargetType targetType, TargetType inputType) {
    // given
    Object target = targetType.create();
    Object input = inputType.create();
    Object[] inputs = {"test", input};
    Range[] ranges = twoRanges(taintedSource());
    // when: input is not tainted
    taintIfAnyTainted(target, inputs, true, NOT_MARKED);
    // then
    assertNull(getTaintedObject(target));
    // when: input is tainted
    TaintedObject taintedFrom = taintObject(input, ranges);
    taintIfAnyTainted(target, inputs, true, NOT_MARKED);
    // then
    TaintedObject tainted = getTaintedObject(target);
    if (target instanceof Taintable) {
      // only first range is kept
      assertTainted(tainted, new Range[] {taintedFrom.getRanges()[0]});
    } else {
      assertTainted(tainted, taintedFrom.getRanges());
    }
  }

  @TableTest({
      "scenario                          | target                                    | "
      + "input                                    ",
      "all target and input combinations | {STRING, STRING_BUILDER, DATE, TAINTABLE} | "
      + "{STRING, STRING_BUILDER, DATE, TAINTABLE}"
  })
  void taintIfAnyTaintedKeepingRangesWithAMark(TargetType targetType, TargetType inputType) {
    // given
    Object target = targetType.create();
    Object input = inputType.create();
    // taintable does not support multiple ranges or marks
    assumeFalse(target instanceof Taintable);
    Object[] inputs = {"test", input};
    Range[] ranges = twoRanges(taintedSource());
    int mark = UNVALIDATED_REDIRECT_MARK;
    // when: input is not tainted
    taintIfAnyTainted(target, inputs, true, mark);
    // then
    assertNull(getTaintedObject(target));
    // when: input is tainted
    TaintedObject taintedFrom = taintObject(input, ranges);
    taintIfAnyTainted(target, inputs, true, mark);
    // then
    assertTainted(getTaintedObject(target), taintedFrom.getRanges(), mark);
  }

  @TableTest({
      "scenario                          | target                                    | "
      + "input                                    ",
      "all target and input combinations | {STRING, STRING_BUILDER, DATE, TAINTABLE} | "
      + "{STRING, STRING_BUILDER, DATE, TAINTABLE}"
  })
  void taintIfAnyTaintedNotKeepingRanges(TargetType targetType, TargetType inputType) {
    // given
    Object target = targetType.create();
    Object input = inputType.create();
    Object[] inputs = {"test", input};
    Range[] ranges = twoRanges(taintedSource());
    // when: input is not tainted
    taintIfAnyTainted(target, inputs, false, NOT_MARKED);
    // then
    assertNull(getTaintedObject(target));
    // when: input is tainted
    TaintedObject taintedFrom = taintObject(input, ranges);
    taintIfAnyTainted(target, inputs, false, NOT_MARKED);
    // then
    assertTainted(
        getTaintedObject(target),
        new Range[] {highestPriorityRange(taintedFrom.getRanges())}
    );
  }

  @TableTest({
      "scenario                          | target                                    | "
      + "input                                    ",
      "all target and input combinations | {STRING, STRING_BUILDER, DATE, TAINTABLE} | "
      + "{STRING, STRING_BUILDER, DATE, TAINTABLE}"
  })
  void taintIfAnyTaintedNotKeepingRangesWithAMark(TargetType targetType, TargetType inputType) {
    // given
    Object target = targetType.create();
    Object input = inputType.create();
    // taintable does not support marks
    assumeFalse(target instanceof Taintable);
    Object[] inputs = {"test", input};
    Range[] ranges = twoRanges(taintedSource());
    int mark = LDAP_INJECTION_MARK;
    // when: input is not tainted
    taintIfAnyTainted(target, inputs, false, mark);
    // then
    assertNull(getTaintedObject(target));
    // when: input is tainted
    TaintedObject taintedFrom = taintObject(input, ranges);
    taintIfAnyTainted(target, inputs, false, mark);
    // then
    assertTainted(
        getTaintedObject(target),
        new Range[] {highestPriorityRange(taintedFrom.getRanges())},
        mark
    );
  }

  @Test
  void taintDeeply() {
    // given
    Map<String, Object> target = new HashMap<>();
    target.put("Hello", " World!");
    target.put("Age", 25);
    // when
    module.taintObjectDeeply(target, GRPC_BODY, clazz -> true);
    // then
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    for (String key : target.keySet()) {
      assertNotNull(taintedObjects.get(key));
    }
    assertNotNull(taintedObjects.get(target.get("Hello")));
    // two keys and one string value
    assertEquals(3, taintedObjects.count());
  }

  @Test
  void taintDeeplyCharSequence() {
    // given
    StringBuilder target = new StringBuilder("taint me");
    // when
    module.taintObjectDeeply(target, GRPC_BODY, clazz -> true);
    // then
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    assertEquals(1, taintedObjects.count());
    TaintedObject tainted = taintedObjects.get(target);
    assertNotNull(tainted);
    Source source = tainted.getRanges()[0].getSource();
    assertEquals(GRPC_BODY, source.getOrigin());
    assertEquals(target.toString(), source.getValue());
  }

  @TableTest({
    "scenario                 | target         | tainted",
    "untainted string         | STRING         | false  ",
    "untainted string builder | STRING_BUILDER | false  ",
    "untainted date           | DATE           | false  ",
    "untainted taintable      | TAINTABLE      | false  ",
    "tainted string           | STRING         | true   ",
    "tainted string builder   | STRING_BUILDER | true   ",
    "tainted date             | DATE           | true   ",
    "tainted taintable        | TAINTABLE      | true   "
  })
  void isTaintedAndFindSource(TargetType targetType, boolean tainted) {
    // given
    Object target = targetType.create();
    Source source = tainted ? taintedSource() : null;
    if (source != null) {
      taintObject(target, source);
    }
    // when
    boolean isTainted = module.isTainted(target);
    // then
    assertEquals(source != null, isTainted);
    // when
    Taintable.Source foundSource = module.findSource(target);
    // then
    assertEquals(source, foundSource);
  }

  @TableTest({
    "scenario                      | target         | resize",
    "string is kept as a reference | STRING         | false ",
    "string builder is copied      | STRING_BUILDER | true  "
  })
  void sourceNamesOverThreshold(TargetType targetType, boolean resize) {
    // given
    Object target = targetType.create(valueOverThreshold());
    String targetValue = target.toString();
    assertTrue(targetValue.length() > MAX_VALUE_LENGTH);
    // when
    if (target instanceof String) {
      module.taintString((String) target, REQUEST_PARAMETER_VALUE);
    } else {
      module.taintObject(target, REQUEST_PARAMETER_VALUE);
    }
    // then
    TaintedObject tainted = ctx.getTaintedObjects().get(target);
    assertNotNull(tainted);
    String sourceValue = tainted.getRanges()[0].getSource().getValue();
    if (resize) {
      assertEquals(MAX_VALUE_LENGTH, sourceValue.length());
    } else {
      assertEquals(targetValue.length(), sourceValue.length());
    }
  }

  /**
   * The {@code value} column gives the type of the source value, where {@code STRING} means the
   * source name itself; {@code taintValue} tells whether the tainted object is the source value or
   * a new instance of the same type.
   */
  @TableTest({
    "scenario                                  | value          | taintValue",
    "value is the name, another string tainted | STRING         | false     ",
    "string builder value, another one tainted | STRING_BUILDER | false     ",
    "date value, another one tainted           | DATE           | false     ",
    "value is the name, name tainted           | STRING         | true      ",
    "string builder value, value tainted       | STRING_BUILDER | true      ",
    "date value, value tainted                 | DATE           | true      "
  })
  void sourceNamesAndValuesShouldNotMakeAStrongReferenceOverTheValue(
      TargetType valueType,
      boolean taintValue
  ) throws ReflectiveOperationException {
    // given
    String name = new String("name");
    Object value = valueType == STRING ? name : valueType.create("name");
    Object toTaint = taintValue ? value : valueType.create("name");
    // when
    if (toTaint instanceof String) {
      module.taintString((String) toTaint, REQUEST_PARAMETER_NAME, name, (CharSequence) value);
    } else {
      module.taintObject(toTaint, REQUEST_PARAMETER_NAME, name, value);
    }
    // then
    TaintedObject tainted = ctx.getTaintedObjects().get(toTaint);
    Source source = tainted.getRanges()[0].getSource();
    Object sourceName = rawField(source, "name");
    Object sourceValue = rawField(source, "value");

    assertNotSame(
        toTaint,
        sourceName,
        "Source name should never be a strong reference to the tainted value"
    );
    assertNotSame(
        toTaint,
        sourceValue,
        "Source value should never be a strong reference to the tainted value"
    );

    if (value instanceof String) {
      assertInstanceOf(Reference.class, sourceValue);
      assertSame(value, ((Reference<?>) sourceValue).get());
    } else if (value instanceof CharSequence) {
      assertInstanceOf(String.class, sourceValue);
      assertEquals(value.toString(), sourceValue);
    } else {
      assertSame(Source.PROPAGATION_PLACEHOLDER, sourceValue);
    }
    if (name == value) {
      assertSame(sourceValue, sourceName);
    } else {
      assertNotSame(sourceValue, sourceName);
      assertSame(name, sourceName);
    }
  }

  @Test
  void propagationOfTheSourceValueForNonCharSequences() throws ReflectiveOperationException {
    // given
    String toTaint = "hello";
    byte[] bytes = toTaint.getBytes();
    // when: tainting a non char sequence object
    module.taintObject(bytes, KAFKA_MESSAGE_KEY);
    // then
    Range[] bytesRanges = ctx.getTaintedObjects().get(bytes).getRanges();
    assertEquals(1, bytesRanges.length);
    Source bytesSource = bytesRanges[0].getSource();
    assertEquals(KAFKA_MESSAGE_KEY, bytesSource.getOrigin());
    assertSame(Source.PROPAGATION_PLACEHOLDER, rawField(bytesSource, "value"));
    assertNull(bytesSource.getValue());
    // when: the object is propagated
    module.taintStringIfTainted(toTaint, bytes);
    // then
    Range[] stringRanges = ctx.getTaintedObjects().get(toTaint).getRanges();
    assertEquals(1, stringRanges.length);
    Source stringSource = stringRanges[0].getSource();
    assertEquals(KAFKA_MESSAGE_KEY, stringSource.getOrigin());
    assertEquals(toTaint, stringSource.getValue());
  }

  private void verifyNoMockInteractions() {
    verifyNoInteractions(tracer, span, reqCtx, traceSegment, reporter, overheadController);
  }

  private void taintIfTainted(Object target, Object input, boolean keepRanges, int mark) {
    if (target instanceof String) {
      module.taintStringIfTainted((String) target, input, keepRanges, mark);
    } else {
      module.taintObjectIfTainted(target, input, keepRanges, mark);
    }
  }

  private void taintIfRangeTainted(Object target, Object input, int start, int length) {
    if (target instanceof String) {
      module.taintStringIfRangeTainted((String) target, input, start, length, false, NOT_MARKED);
    } else {
      module.taintObjectIfRangeTainted(target, input, start, length, false, NOT_MARKED);
    }
  }

  private void taintIfAnyTainted(Object target, Object[] inputs, boolean keepRanges, int mark) {
    if (target instanceof String) {
      module.taintStringIfAnyTainted((String) target, inputs, keepRanges, mark);
    } else {
      module.taintObjectIfAnyTainted(target, inputs, keepRanges, mark);
    }
  }

  private TaintedObject getTaintedObject(Object target) {
    return TaintUtils.getTaintedObject(ctx.getTaintedObjects(), target);
  }

  private TaintedObject taintObject(Object target, Source source) {
    return TaintUtils.taintObject(ctx.getTaintedObjects(), target, source);
  }

  private TaintedObject taintObject(Object target, Range[] ranges) {
    if (target instanceof Taintable) {
      ((Taintable) target).$$DD$setSource(ranges[0].getSource());
    } else {
      ctx.getTaintedObjects().taint(target, ranges);
    }
    return getTaintedObject(target);
  }

  private static Arguments notTaintableCase(
      String description,
      Consumer<PropagationModule> call,
      ContextCall contextCall
  ) {
    return arguments(description, call, contextCall);
  }

  private static Arguments withoutSpanCase(String description, Consumer<PropagationModule> call) {
    return arguments(description, call);
  }

  private static Date date() {
    // Use a fixed date
    return new Date(1234567890);
  }

  private static String valueOverThreshold() {
    return IntStream
      .rangeClosed(0, MAX_VALUE_LENGTH * 2)
      .mapToObj(Integer::toString)
      .collect(joining());
  }

  private static Source taintedSource() {
    return taintedSource("value");
  }

  private static Source taintedSource(String value) {
    return new Source(REQUEST_PARAMETER_VALUE, "name", value);
  }

  private static Range[] twoRanges(Source source) {
    return new Range[] {new Range(0, 1, source, NOT_MARKED), new Range(1, 1, source, NOT_MARKED)};
  }

  /**
   * Reads a {@link Source} field without the conversions applied by its getters.
   */
  private static Object rawField(Source source, String fieldName)
      throws ReflectiveOperationException {
    Field field = Source.class.getDeclaredField(fieldName);
    field.setAccessible(true);
    return field.get(source);
  }

  private static void assertTainted(TaintedObject tainted, Range[] ranges) {
    assertTainted(tainted, ranges, NOT_MARKED);
  }

  private static void assertTainted(TaintedObject tainted, Range[] ranges, int mark) {
    assertNotNull(tainted);
    assertEquals(ranges.length, tainted.getRanges().length);
    for (int index = 0; index < ranges.length; index++) {
      Range expected = ranges[index];
      Range range = tainted.getRanges()[index];
      if (mark == NOT_MARKED) {
        assertEquals(expected.getMarks(), range.getMarks());
      } else {
        assertTrue((range.getMarks() & mark) > 0);
      }
      Source source = range.getSource();
      Source expectedSource = expected.getSource();
      assertEquals(expectedSource.getOrigin(), source.getOrigin());
      assertEquals(expectedSource.getName(), source.getName());
      assertEquals(expectedSource.getValue(), source.getValue());
    }
  }

  /**
   * Calls a module method taking a context as first argument.
   */
  @FunctionalInterface
  interface ContextCall {
    void call(PropagationModule module, IastContext ctx);
  }

  /**
   * Kind of object to taint, built fresh for each test case.
   */
  enum TargetType {
    STRING("string"),
    STRING_BUILDER("stringBuilder"),
    DATE(null),
    TAINTABLE(null);
    private final String defaultValue;

    TargetType(String defaultValue) {
      this.defaultValue = defaultValue;
    }

    Object create() {
      return create(defaultValue);
    }

    Object create(String value) {
      switch (this) {
        case STRING:
          return new String(value);
        case STRING_BUILDER:
          return new StringBuilder(value);
        case DATE:
          return date();
        default:
          return new MockTaintable();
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
      return Taintable.class.getName();
    }
  }
}
