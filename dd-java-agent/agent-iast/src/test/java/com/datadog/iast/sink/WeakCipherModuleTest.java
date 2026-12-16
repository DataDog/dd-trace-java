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
import datadog.trace.api.iast.sink.WeakCipherModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

class WeakCipherModuleTest extends IastModuleImplJavaTestBase {

  private WeakCipherModule module;

  @BeforeEach
  void setup() {
    module = new WeakCipherModuleImpl(dependencies);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "DES",
        "DES/CBC/NoPadding",
        "DESede/CBC/NoPadding",
        "DESede",
        "3DES",
        "TripleDES",
        "3des/CBC/NoPadding",
        "tripleDes/CBC/NoPadding",
        " 3DES",
        "TripleDES ",
        "\tTripleDES\t",
        "3des /CBC/NoPadding",
        "tripleDes / CBC / NoPadding",
        "PBEWithMD5AndDES",
        "PBEWithMD5AndTripleDES",
        "PBEWithSHA1AndDESede",
        "PBEWithHmacSHA1AndAES_128",
        "PBEWithHmacSHA224AndAES_128",
        "PBEWithHmacSHA256AndAES_128",
        "PBEWithHmacSHA384AndAES_128",
        "PBEWithHmacSHA512AndAES_128",
        "PBEWithHmacSHA1AndAES_256",
        "PBEWithHmacSHA224AndAES_256",
        "PBEWithHmacSHA256AndAES_256",
        "PBEWithHmacSHA384AndAES_256",
        "PBEWithHmacSHA512AndAES_256",
        "RC2",
        "Blowfish",
        "ARCFOUR",
        "DESedeWrap",
        "PBEWithSHA1AndRC2_128",
        "PBEWithSHA1AndRC4_40",
        "PBEWithSHA1AndRC4_128",
        "PBEWithHmacSHA1AndAES_128"
      })
  void iastModuleVulnerableCipherAlgorithm(String algorithm) {
    // when
    module.onCipherAlgorithm(algorithm);

    // then
    ArgumentCaptor<Vulnerability> captor = ArgumentCaptor.forClass(Vulnerability.class);
    verify(reporter).report(any(), captor.capture());
    Vulnerability vuln = captor.getValue();
    assertNotNull(vuln);
    assertEquals(VulnerabilityType.WEAK_CIPHER, vuln.getType());
    assertEquals(new Evidence(algorithm), vuln.getEvidence());
    assertNotNull(vuln.getLocation());
    // mirrors the Groovy original's `0 * _` on its reporter mock
    verifyNoMoreInteractions(reporter);
  }

  @ParameterizedTest
  @ValueSource(strings = {"SecureAlgorithm", "3DESOther", "TripleDESOther", "TripleDES Other"})
  void iastModuleNotBlocklistedCipherAlgorithm(String algorithm) {
    // when
    module.onCipherAlgorithm(algorithm);

    // then: mirrors the Groovy original's `0 * _` on its reporter mock
    verifyNoInteractions(reporter);
  }
}
