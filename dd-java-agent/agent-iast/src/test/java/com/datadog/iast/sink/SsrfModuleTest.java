package com.datadog.iast.sink;

import static com.datadog.iast.model.VulnerabilityType.SSRF;
import static datadog.trace.api.iast.VulnerabilityMarks.SSRF_MARK;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.datadog.iast.IastModuleImplJavaTestBase;
import com.datadog.iast.model.Range;
import com.datadog.iast.model.Source;
import com.datadog.iast.taint.Ranges;
import datadog.context.Context;
import datadog.trace.api.iast.SourceTypes;
import datadog.trace.api.iast.sink.SsrfModule;
import datadog.trace.test.junit.utils.context.AllowContextTestingExtension;
import datadog.trace.test.junit.utils.context.LegacyContextTestingExtension;
import java.net.MalformedURLException;
import java.net.URL;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.tabletest.junit.TableTest;

@ExtendWith({AllowContextTestingExtension.class, LegacyContextTestingExtension.class})
class SsrfModuleTest extends IastModuleImplJavaTestBase {

  private SsrfModule module;

  @BeforeEach
  void setup() {
    module = new SsrfModuleImpl(dependencies);
  }

  @Test
  void testNullHost() {
    module.onURLConnection(null);

    verifyNoInteractions(reporter, overheadController, tracer);
  }

  @TableTest({
    "scenario | spec            | asUrl",
    "URL      | http://test.com | true ",
    "String   | http://test.com | false"
  })
  void testSsrfDetection(String spec, boolean asUrl) throws MalformedURLException {
    Object url = asUrl ? new URL(spec) : spec;

    // report is not called if no active span
    when(tracer.currentContext()).thenReturn(Context.root());
    module.onURLConnection(url);
    verify(reporter, never()).report(any(), any());

    // report is not called if url is not tainted
    when(tracer.currentContext()).thenReturn(span);
    module.onURLConnection(url);
    verify(reporter, never()).report(any(), any());

    // report is called when the url is tainted
    taint(url);
    module.onURLConnection(url);
    verify(reporter).report(eq(span), argThat(vul -> vul.getType() == SSRF));
  }

  @Test
  void ifAllRangesFromTaintedElementHaveSsrfMarkVulnerabilityIsNotReported()
      throws MalformedURLException {
    // given
    URL value = new URL("http://test.com");
    Range[] ranges = {
      new Range(0, 2, new Source(SourceTypes.REQUEST_HEADER_VALUE, "name1", "value"), SSRF_MARK),
      new Range(4, 1, new Source(SourceTypes.REQUEST_PARAMETER_NAME, "name2", "value"), SSRF_MARK)
    };
    ctx.getTaintedObjects().taint(value, ranges);

    // when
    module.onURLConnection(value);

    // then
    verify(reporter, never()).report(any(), any());
  }

  private void taint(Object value) {
    ctx.getTaintedObjects()
        .taint(
            value,
            Ranges.forObject(
                new Source(SourceTypes.REQUEST_PARAMETER_VALUE, "name", value.toString())));
  }
}
