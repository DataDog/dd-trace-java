package com.datadog.iast.sink;

import static com.datadog.iast.model.VulnerabilityType.UNTRUSTED_DESERIALIZATION;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.datadog.iast.IastModuleImplJavaTestBase;
import com.datadog.iast.model.Source;
import com.datadog.iast.taint.Ranges;
import datadog.trace.api.iast.SourceTypes;
import datadog.trace.api.iast.sink.UntrustedDeserializationModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class UntrustedDeserializationModuleTest extends IastModuleImplJavaTestBase {

  private UntrustedDeserializationModule module;

  @BeforeEach
  void setup() {
    module = new UntrustedDeserializationModuleImpl(dependencies);
  }

  @Test
  void testNullValueWithObjectNull() {
    module.onObject(null);

    // mirrors the Groovy original's `0 * _` on its reporter mock
    verifyNoInteractions(reporter);
  }

  @Test
  void testUntrustedDeserializationDetection() {
    Object object = new Object();

    // without tainted object
    module.onObject(object);
    verify(reporter, never()).report(any(), any());

    // with tainted object
    taint(object);
    module.onObject(object);
    verify(reporter).report(any(), argThat(vul -> vul.getType() == UNTRUSTED_DESERIALIZATION));
  }

  private void taint(Object value) {
    ctx.getTaintedObjects()
        .taint(
            value,
            Ranges.forObject(new Source(SourceTypes.REQUEST_BODY, "name", value.toString())));
  }
}
