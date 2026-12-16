package com.datadog.iast.sink;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import com.datadog.iast.IastModuleImplJavaTestBase;
import com.datadog.iast.model.Evidence;
import com.datadog.iast.model.Vulnerability;
import com.datadog.iast.model.VulnerabilityType;
import datadog.trace.api.iast.sink.StacktraceLeakModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class StacktraceLeakModuleTest extends IastModuleImplJavaTestBase {

  private StacktraceLeakModule module;

  @BeforeEach
  void setup() {
    module = new StacktraceLeakModuleImpl(dependencies);
  }

  @Test
  void iastStacktraceLeakModule() {
    // given
    Exception throwable = new Exception("some exception");
    String moduleName = "moduleName";
    String className = "className";
    String methodName = "methodName";

    // when
    module.onStacktraceLeak(throwable, moduleName, className, methodName);

    // then
    verify(tracer).activeSpan();
    ArgumentCaptor<Vulnerability> captor = ArgumentCaptor.forClass(Vulnerability.class);
    verify(reporter).report(any(), captor.capture());
    Vulnerability vuln = captor.getValue();
    assertNotNull(vuln);
    assertEquals(VulnerabilityType.STACKTRACE_LEAK, vuln.getType());
    assertEquals(
        new Evidence("ExceptionHandler in moduleName \r\nthrown java.lang.Exception"),
        vuln.getEvidence());
    assertNotNull(vuln.getLocation());
    // mirrors the Groovy original's `0 * _` on its tracer and reporter mocks
    verifyNoMoreInteractions(tracer, reporter);
  }

  @Test
  void iastStacktraceLeakNoException() {
    // when
    module.onStacktraceLeak(null, null, null, null);

    // then: mirrors the Groovy original's `0 * _` on its tracer and reporter mocks
    verifyNoInteractions(tracer, reporter);
  }
}
