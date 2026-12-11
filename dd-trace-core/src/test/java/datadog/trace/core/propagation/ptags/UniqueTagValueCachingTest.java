package datadog.trace.core.propagation.ptags;

import static datadog.trace.core.propagation.PropagationTags.HeaderType.DATADOG;
import static datadog.trace.core.propagation.PropagationTags.HeaderType.W3C;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import datadog.trace.api.llmobs.LLMObsPropagationValues;
import datadog.trace.core.propagation.PropagationTags;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Values unique to a trace or span skip the tag value cache; values that repeat use it.
 */
class UniqueTagValueCachingTest {
  private static final PropagationTags.Factory FACTORY = PropagationTags.factory();

  @Test
  void lastParentIdIsNotCached() {
    CharSequence first = FACTORY
      .fromHeaderValue(W3C, "dd=s:1;p:00f067aa0ba902b7")
      .getLastParentId();
    CharSequence second =
        FACTORY.fromHeaderValue(W3C, "dd=s:1;p:00f067aa0ba902b7").getLastParentId();

    assertEquals(first, second);
    assertNotSame(first, second);
  }

  @Test
  void llmObsIdsAreNotCachedButOtherLlmObsValuesAre() {
    String id = "x0123456789abcdef";
    String mlApp = "xchatbot";

    assertNotSame(
        PTagsCodec.tagValue(TagElement.Encoding.DATADOG, PTagsCodec.LLMOBS_TRACE_ID_TAG, id, 1, 17),
        PTagsCodec.tagValue(TagElement.Encoding.DATADOG, PTagsCodec.LLMOBS_TRACE_ID_TAG, id, 1, 17)
    );
    assertSame(
        PTagsCodec.tagValue(TagElement.Encoding.DATADOG, PTagsCodec.LLMOBS_ML_APP_TAG, mlApp, 1, 8),
        PTagsCodec.tagValue(TagElement.Encoding.DATADOG, PTagsCodec.LLMOBS_ML_APP_TAG, mlApp, 1, 8)
    );
  }

  @Test
  void rootParentMarkerIsStillCached() {
    String header = "xundefined";
    TagValue first = PTagsCodec.tagValue(
        TagElement.Encoding.DATADOG,
        PTagsCodec.LLMOBS_PARENT_ID_TAG,
        header,
        1,
        10
    );
    TagValue second = PTagsCodec.tagValue(
        TagElement.Encoding.DATADOG,
        PTagsCodec.LLMOBS_PARENT_ID_TAG,
        header,
        1,
        10
    );

    assertEquals(TagValue.from(TagElement.Encoding.DATADOG, "undefined"), first);
    assertSame(first, second);
  }

  @Test
  void injectedLlmObsIdsAreNotCachedButTheRootMarkerAndOtherValuesAre() {
    LLMObsTagValues first = LLMObsTagValues.from(injected("0123456789abcdef", "4567"));
    LLMObsTagValues second = LLMObsTagValues.from(injected("0123456789abcdef", "4567"));

    assertEquals(first.traceId, second.traceId);
    assertNotSame(first.traceId, second.traceId);
    assertNotSame(first.parentId, second.parentId);
    assertNotSame(first.parentAgentSpanId, second.parentAgentSpanId);
    assertSame(first.mlApp, second.mlApp);

    LLMObsTagValues root = LLMObsTagValues.from(injected("0123456789abcdef", "undefined"));
    LLMObsTagValues otherRoot = LLMObsTagValues.from(injected("fedcba9876543210", "undefined"));
    assertEquals(TagValue.from(TagElement.Encoding.DATADOG, "undefined"), root.parentId);
    assertSame(root.parentId, otherRoot.parentId);
  }

  private static LLMObsPropagationValues injected(String traceId, String parentId) {
    return new LLMObsPropagationValues(
        traceId,
        "chatbot",
        null,
        parentId + "1",
        null,
        parentId,
        null,
        null
    );
  }

  /**
   * Through each header parser, not just {@link PTagsCodec#tagValue}: parsing the same header twice
   * gives a fresh trace id but the cached ML app, so either parser reverting to {@code
   * TagValue.from} for ids fails here.
   */
  @Test
  void bothHeaderParsersSkipTheCacheForIdsOnly() {
    String traceId = "0123456789abcdef0123456789abcdef";
    assertParsedIdsAreNotCached(
        DATADOG,
        "_dd.p.llmobs_trace_id=" + traceId + ",_dd.p.llmobs_ml_app=chatbot,_dd.p.dm=-1"
    );
    assertParsedIdsAreNotCached(
        W3C,
        "dd=s:1;t.llmobs_trace_id:" + traceId + ";t.llmobs_ml_app:chatbot;t.dm:-1"
    );
  }

  private static void assertParsedIdsAreNotCached(PropagationTags.HeaderType type, String header) {
    LLMObsTagValues first = extracted(FACTORY.fromHeaderValue(type, header));
    LLMObsTagValues second = extracted(FACTORY.fromHeaderValue(type, header));

    assertNotNull(first.traceId, () -> type + ": trace id not extracted");
    assertEquals(first.traceId, second.traceId, type::toString);
    assertNotSame(first.traceId, second.traceId, type::toString);
    assertSame(first.mlApp, second.mlApp, type::toString);
  }

  private static LLMObsTagValues extracted(PropagationTags tags) {
    return ((PTagsFactory.PTags) tags).getExtractedLLMObsTagValues();
  }

  @Test
  void llmObsIdsParseTheSame() {
    String header = "_dd.p.llmobs_trace_id=0123456789abcdef0123456789abcdef,_dd.p.dm=-1";

    Map<String, String> tagMap = FACTORY.fromHeaderValue(DATADOG, header).createTagMap();

    assertEquals(
        "0123456789abcdef0123456789abcdef",
        tagMap.get("_dd.p.llmobs_trace_id"),
        tagMap::toString
    );
  }
}
