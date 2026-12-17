package com.datadog.iast.sink;

import static datadog.trace.api.iast.InstrumentationBridgeTestHelper.clearIastModules;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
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

class HstsMissingHeaderModuleTest extends IastModuleImplJavaTestBase {

  private HstsMissingHeaderModuleImpl module;

  @BeforeEach
  void setup() {
    // drop modules registered by other tests so that only the HSTS module reacts to the request end
    clearIastModules();
    module = new HstsMissingHeaderModuleImpl(dependencies);
    InstrumentationBridge.registerIastModule(module);
  }

  @Test
  void hstsVulnerability() {
    // given
    RequestEndedHandler handler = new RequestEndedHandler(dependencies);
    ctx.setxForwardedProto("https");
    ctx.setContentType("text/html");
    when(span.getTags()).thenReturn(tags("https://localhost/a", 200));

    // when
    Flow<Void> flow = handler.apply(reqCtx, span);

    // then
    assertEquals(Flow.Action.Noop.INSTANCE, flow.getAction());
    assertNull(flow.getResult());
    verify(traceSegment).setTagTop("_dd.iast.enabled", 1);
    verify(overheadController).releaseRequest();
    verify(reporter)
        .report(any(), argThat(vul -> vul.getType() == VulnerabilityType.HSTS_HEADER_MISSING));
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
  void noHstsVulnerabilityReported(String url, int status) {
    // given
    RequestEndedHandler handler = new RequestEndedHandler(dependencies);
    ctx.setxForwardedProto("https");
    ctx.setContentType("text/html");
    when(span.getTags()).thenReturn(tags(url, status));

    // when
    Flow<Void> flow = handler.apply(reqCtx, span);

    // then
    assertEquals(Flow.Action.Noop.INSTANCE, flow.getAction());
    assertNull(flow.getResult());
    verify(traceSegment).setTagTop("_dd.iast.enabled", 1);
    verify(overheadController).releaseRequest();
    verify(reporter, never()).report(any(), any());
  }

  @Test
  void ignoreIfContextIsNull() {
    // when
    module.onRequestEnd(null, null);

    // then
    verifyNoInteractions(reporter, overheadController, traceSegment);
  }

  @Test
  void exceptionNotThrownIfIgSpanInfoIsNull() {
    assertDoesNotThrow(() -> module.onRequestEnd(ctx, null));
  }

  @TableTest({
    "scenario                | value           | expected",
    "zero                    | max-age=0       | false   ",
    "negative                | max-age=-1      | false   ",
    "null                    |                 | false   ",
    "empty                   | ''              | false   ",
    "missing equals sign     | max-age-3       | false   ",
    "random text             | ramdom          | false   ",
    "positive                | max-age=10      | true    ",
    "positive with leading 0 | max-age=0122344 | true    "
  })
  void testMaxAge(String value, boolean expected) {
    // when
    boolean result = HstsMissingHeaderModuleImpl.isValidMaxAge(value);

    // then
    assertEquals(expected, result);
  }

  private static TagMap tags(String url, int status) {
    Map<String, Object> tags = new HashMap<>();
    tags.put("http.url", url);
    tags.put("http.status_code", status);
    return TagMap.fromMap(tags);
  }
}
