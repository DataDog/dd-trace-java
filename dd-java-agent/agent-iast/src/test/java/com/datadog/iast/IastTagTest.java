package com.datadog.iast;

import static datadog.trace.api.config.IastConfig.IAST_ENABLED;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import datadog.trace.api.internal.TraceSegment;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.util.DDJavaSpecification;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class IastTagTest extends DDJavaSpecification {

  private static final String ENABLED_TAG_KEY = "_dd.iast.enabled";

  /** The predefined {@link IastTag.Enabled} tags under test. */
  enum EnabledTag {
    ANALYZED(IastTag.Enabled.ANALYZED),
    SKIPPED(IastTag.Enabled.SKIPPED);

    final IastTag tag;

    EnabledTag(IastTag tag) {
      this.tag = tag;
    }
  }

  @TableTest({
    "scenario | enabledTag | expectedValue",
    "analyzed | ANALYZED   | 1            ",
    "skipped  | SKIPPED    | 0            "
  })
  void tagsAreSentOnTheSegment(EnabledTag enabledTag, int expectedValue) {
    // given
    TraceSegment segment = mock(TraceSegment.class);

    // when
    enabledTag.tag.setTagTop(segment);

    // then
    verify(segment).setTagTop(ENABLED_TAG_KEY, expectedValue);
  }

  @TableTest({
    "scenario | enabledTag",
    "analyzed | ANALYZED  ",
    "skipped  | SKIPPED   "
  })
  void tagsDontFailWithNullSegment(EnabledTag enabledTag) {
    // when / then
    assertDoesNotThrow(() -> enabledTag.tag.setTagTop(null));
  }

  @TableTest({
    "scenario | enabledTag | expectedValue",
    "analyzed | ANALYZED   | 1            ",
    "skipped  | SKIPPED    | 0            "
  })
  void tagsAreSentOnTheSpan(EnabledTag enabledTag, int expectedValue) {
    // given
    AgentSpan span = mock(AgentSpan.class);

    // when
    enabledTag.tag.setTag(span);

    // then
    verify(span).setTag(ENABLED_TAG_KEY, (Object) expectedValue);
  }

  @TableTest({
    "scenario | enabledTag",
    "analyzed | ANALYZED  ",
    "skipped  | SKIPPED   "
  })
  void tagsDontFailWithNullSpan(EnabledTag enabledTag) {
    // when / then
    assertDoesNotThrow(() -> enabledTag.tag.setTag(null));
  }

  @Test
  @WithConfig(key = IAST_ENABLED, value = "false")
  void enabledTagsAreNotSetIfIastIsOptOut() {
    // given
    AgentSpan span = mock(AgentSpan.class);
    TraceSegment segment = mock(TraceSegment.class);
    IastTag tag = IastTag.Enabled.withValue(1);

    // when
    tag.setTag(span);

    // then
    verifyNoInteractions(span, segment);

    // when
    tag.setTagTop(segment);

    // then
    verifyNoInteractions(span, segment);
  }
}
