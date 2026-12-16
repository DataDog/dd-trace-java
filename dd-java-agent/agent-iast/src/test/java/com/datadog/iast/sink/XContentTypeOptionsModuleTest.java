package com.datadog.iast.sink;

import static datadog.trace.api.iast.InstrumentationBridgeTestHelper.clearIastModules;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.datadog.iast.IastModuleImplJavaTestBase;
import com.datadog.iast.RequestEndedHandler;
import com.datadog.iast.model.VulnerabilityType;
import datadog.trace.api.TagMap;
import datadog.trace.api.gateway.Flow;
import datadog.trace.api.iast.InstrumentationBridge;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class XContentTypeOptionsModuleTest extends IastModuleImplJavaTestBase {

  private XContentTypeModuleImpl module;

  @BeforeEach
  void setup() {
    clearIastModules();
    module = new XContentTypeModuleImpl(dependencies);
    InstrumentationBridge.registerIastModule(module);
  }

  @Test
  void xContentOptionsSniffingVulnerability() {
    // given
    RequestEndedHandler handler = new RequestEndedHandler(dependencies);
    ctx.setContentType("text/html");
    when(span.getTags()).thenReturn(spanTags(null, 200));

    // when
    Flow<Void> flow = handler.apply(reqCtx, span);

    // then
    assertEquals(Flow.Action.Noop.INSTANCE, flow.getAction());
    assertNull(flow.getResult());
    verify(traceSegment).setTagTop("_dd.iast.enabled", 1);
    verify(reporter)
        .report(
            any(), argThat(vul -> vul.getType() == VulnerabilityType.XCONTENTTYPE_HEADER_MISSING));
  }

  @TableTest({
    "scenario              | url                 | status",
    "temporary redirect    | https://localhost/a | 307   ",
    "moved permanently     | https://localhost/a | 301   ",
    "moved temporarily     | https://localhost/a | 302   ",
    "not modified          | https://localhost/a | 304   ",
    "not found             | https://localhost/a | 404   ",
    "gone                  | https://localhost/a | 410   ",
    "internal server error | https://localhost/a | 500   "
  })
  void noXContentOptionsSniffingReported(String url, int status) {
    // given
    RequestEndedHandler handler = new RequestEndedHandler(dependencies);
    ctx.setxForwardedProto("https");
    ctx.setContentType("text/html");
    when(span.getTags()).thenReturn(spanTags(url, status));

    // when
    Flow<Void> flow = handler.apply(reqCtx, span);

    // then
    assertEquals(Flow.Action.Noop.INSTANCE, flow.getAction());
    assertNull(flow.getResult());
    verify(traceSegment).setTagTop("_dd.iast.enabled", 1);
    verify(reporter, never()).report(any(), any());
  }

  @Test
  void ignoreIfContextIsNull() {
    // when
    module.onRequestEnd(null, null);

    // then: mirrors the Groovy original's `0 * _` on its reporter and trace segment mocks
    verifyNoInteractions(reporter, traceSegment);
  }

  private static TagMap spanTags(String url, int status) {
    Map<String, Object> tags = new HashMap<>();
    if (url != null) {
      tags.put("http.url", url);
    }
    tags.put("http.status_code", status);
    return TagMap.fromMap(tags);
  }
}
