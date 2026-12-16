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
import datadog.trace.api.iast.sink.WeakHashModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

class WeakHashModuleTest extends IastModuleImplJavaTestBase {

  private WeakHashModule module;

  @BeforeEach
  void setup() {
    module = new WeakHashModuleImpl(dependencies);
  }

  @ParameterizedTest
  @ValueSource(strings = {"MD2", "MD5", "md2", "md5", "RIPEMD128", "MD4"})
  void iastModuleVulnerableHashAlgorithm(String algorithm) {
    // when
    module.onHashingAlgorithm(algorithm);

    // then
    ArgumentCaptor<Vulnerability> captor = ArgumentCaptor.forClass(Vulnerability.class);
    verify(reporter).report(any(), captor.capture());
    Vulnerability vuln = captor.getValue();
    assertNotNull(vuln);
    assertEquals(VulnerabilityType.WEAK_HASH, vuln.getType());
    assertEquals(new Evidence(algorithm), vuln.getEvidence());
    assertNotNull(vuln.getLocation());
    // mirrors the Groovy original's `0 * _` on its reporter mock
    verifyNoMoreInteractions(reporter);
  }

  @Test
  void iastModuleSecureHashAlgorithm() {
    // when
    module.onHashingAlgorithm("SHA-256");

    // then: mirrors the Groovy original's `0 * _` on its reporter mock
    verifyNoInteractions(reporter);
  }
}
