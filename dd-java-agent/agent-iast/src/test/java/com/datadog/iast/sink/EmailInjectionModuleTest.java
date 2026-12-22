package com.datadog.iast.sink;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;

import com.datadog.iast.IastModuleImplJavaTestBase;
import com.datadog.iast.model.Vulnerability;
import com.datadog.iast.model.VulnerabilityType;
import com.datadog.iast.propagation.PropagationModuleImpl;
import datadog.trace.api.iast.SourceTypes;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class EmailInjectionModuleTest extends IastModuleImplJavaTestBase {

  private EmailInjectionModuleImpl module;

  @BeforeEach
  void setup() {
    module = new EmailInjectionModuleImpl(dependencies);
  }

  @Test
  void testOnSendEmailWithNullMessageContent() {
    assertDoesNotThrow(() -> module.onSendEmail(null));
  }

  @Test
  void testOnSendEmailWithNonNullMessageContent() {
    // given
    String messageContent = "test message";
    PropagationModuleImpl propagationModule = new PropagationModuleImpl();
    propagationModule.taintObject(messageContent, SourceTypes.NONE);

    // when
    module.onSendEmail(messageContent);

    // then
    ArgumentCaptor<Vulnerability> captor = ArgumentCaptor.forClass(Vulnerability.class);
    verify(reporter).report(any(), captor.capture());
    Vulnerability vulnerability = captor.getValue();
    assertEquals(VulnerabilityType.EMAIL_HTML_INJECTION, vulnerability.getType());
    assertEquals(messageContent, vulnerability.getEvidence().getValue());
  }
}
