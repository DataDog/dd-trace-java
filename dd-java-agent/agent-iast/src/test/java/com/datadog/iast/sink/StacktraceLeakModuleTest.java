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
import datadog.trace.test.junit.utils.context.AllowContextTestingExtension;
import datadog.trace.test.junit.utils.context.LegacyContextTestingExtension;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;

@ExtendWith({AllowContextTestingExtension.class, LegacyContextTestingExtension.class})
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
    verify(tracer).currentContext();
    ArgumentCaptor<Vulnerability> captor = ArgumentCaptor.forClass(Vulnerability.class);
    verify(reporter).report(any(), captor.capture());
    Vulnerability vuln = captor.getValue();
    assertNotNull(vuln);
    assertEquals(VulnerabilityType.STACKTRACE_LEAK, vuln.getType());
    assertEquals(
        new Evidence("ExceptionHandler in moduleName \r\nthrown java.lang.Exception"),
        vuln.getEvidence());
    assertNotNull(vuln.getLocation());
    verifyNoMoreInteractions(tracer, reporter);
  }

  @Test
  void iastStacktraceLeakNoException() {
    // when
    module.onStacktraceLeak(null, null, null, null);

    // then
    verifyNoInteractions(tracer, reporter);
  }
}
