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
  @ValueSource(
      strings = {
        "MD2",
        "MD5",
        "md2",
        "md5",
        "RIPEMD128",
        "MD4",
        "SHA",
        "sha",
        "1.3.14.3.2.26",
        "OID.1.3.14.3.2.26",
        "oid.1.3.14.3.2.26",
        "1.2.840.113549.2.5",
        "OID.1.2.840.113549.2.5",
        "1.2.840.113549.2.2",
        "OID.1.2.840.113549.2.2"
      })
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
    verifyNoMoreInteractions(reporter);
  }

  // RIPEMD160 is out of scope of the default; " MD5" is not trimmed because MessageDigest rejects
  // it
  @ParameterizedTest
  @ValueSource(strings = {"SHA-256", "SHA-384", "SHA-512", "SHA3-256", "RIPEMD160", " MD5"})
  void iastModuleSecureHashAlgorithm(String algorithm) {
    // when
    module.onHashingAlgorithm(algorithm);

    // then
    verifyNoInteractions(reporter);
  }
}
